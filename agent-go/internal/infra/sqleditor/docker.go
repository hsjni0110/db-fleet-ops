package sqleditor

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

var uuidPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
var runtimePattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

type Docker struct {
	HostID          string
	HelperDirectory string
	Call            func(context.Context, []byte, ...string) ([]byte, error)
}

func (d *Docker) call(ctx context.Context, input []byte, args ...string) ([]byte, error) {
	if d.Call != nil {
		return d.Call(ctx, input, args...)
	}
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stdin = bytes.NewReader(input)
	return cmd.Output()
}

// Execute는 이름 대신 불변 Docker ID와 관리 label을 검증한 뒤 stdin으로 SQL을 전송한다.
func (d *Docker) Execute(ctx context.Context, c Command) Report {
	if c.HostID != d.HostID || !runtimePattern.MatchString(c.RuntimeID) || !uuidPattern.MatchString(c.ID) || !uuidPattern.MatchString(c.ServerUUID) || ValidateSQL(c.SQL) != nil {
		return failure("INVALID_TARGET_OR_SQL")
	}
	deadline := time.Now().Add(50 * time.Second)
	if c.Deadline.Add(5 * time.Second).Before(deadline) {
		deadline = c.Deadline.Add(5 * time.Second)
	}
	ctx, cancel := context.WithDeadline(ctx, deadline)
	defer cancel()
	b, err := d.call(ctx, nil, "inspect", c.RuntimeID)
	if err != nil {
		return failure("TARGET_UNAVAILABLE")
	}
	var containers []struct {
		ID     string `json:"Id"`
		Config struct{ Labels map[string]string }
		State  struct{ Running bool }
	}
	if json.Unmarshal(b, &containers) != nil || len(containers) != 1 {
		return failure("INVALID_TARGET")
	}
	s := containers[0]
	l := s.Config.Labels
	if s.ID != c.RuntimeID || !s.State.Running || l["db-fleetops.host-id"] != c.HostID || l["db-fleetops.instance-id"] != c.InstanceID || l["db-fleetops.command-id"] == "" || l["db-fleetops.recovery"] == "true" {
		return failure("OWNERSHIP_MISMATCH")
	}
	b, err = d.call(ctx, nil, "exec", c.RuntimeID, "uname", "-m")
	if err != nil {
		return failure("ARCH_UNAVAILABLE")
	}
	arch := ""
	switch strings.TrimSpace(string(b)) {
	case "x86_64":
		arch = "amd64"
	case "aarch64", "arm64":
		arch = "arm64"
	default:
		return failure("ARCH_UNSUPPORTED")
	}
	dir := d.HelperDirectory
	if dir == "" {
		dir = "/app"
	}
	destination := "/tmp/fleetops-sql-editor-" + c.ID
	if _, err = d.call(ctx, nil, "cp", fmt.Sprintf("%s/sql-editor-executor-%s", dir, arch), c.RuntimeID+":"+destination); err != nil {
		return failure("HELPER_COPY_FAILED")
	}
	defer func() {
		clean, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_, _ = d.call(clean, nil, "exec", c.RuntimeID, "rm", "-f", destination)
	}()
	data, _ := json.Marshal(c)
	b, err = d.call(ctx, data, "exec", "-i", c.RuntimeID, destination)
	if err != nil {
		r := failure("EXECUTION_UNCONFIRMED")
		r.Result.ExecutionStarted = true
		r.State = "REQUIRES_INSPECTION"
		r.RuntimeStopped = false
		return r
	}
	var report Report
	if len(b) > 2<<20 || json.Unmarshal(b, &report) != nil {
		r := failure("RESULT_UNCONFIRMED")
		r.Result.ExecutionStarted = true
		r.State = "REQUIRES_INSPECTION"
		r.RuntimeStopped = false
		return r
	}
	return report
}
