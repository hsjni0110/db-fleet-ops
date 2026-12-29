package workload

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

// Runtime은 Runner 생성과 소유권 확인 및 종료를 분리한다.
type Runtime interface {
	Start(context.Context, Command) error
	Query(context.Context, Command) (bool, bool, *Report, error)
	Stop(context.Context, Command) error
}

// Docker은 제한된 Docker Runner를 관리하며 비밀은 stdin으로만 전달한다.
type Docker struct {
	HostID    string
	Image     string
	Network   string
	Directory string
	Exec      func(context.Context, ...string) ([]byte, error)
	Send      func(context.Context, []byte, ...string) error
}

var safeID = regexp.MustCompile(`^[a-zA-Z0-9-]{1,80}$`)

func name(c Command) string { return "fleetops-workload-" + c.ID }
func (d *Docker) call(ctx context.Context, args ...string) ([]byte, error) {
	if d.Exec != nil {
		return d.Exec(ctx, args...)
	}
	b, err := exec.CommandContext(ctx, "docker", args...).Output()
	if err != nil {
		return nil, fmt.Errorf("docker operation failed")
	}
	return b, nil
}

// Start는 재시작 없는 제한 컨테이너를 한 번만 생성한다.
func (d *Docker) Start(ctx context.Context, c Command) error {
	if !safeID.MatchString(c.ID) || c.HostID != d.HostID || d.Image == "" || c.CPU != 0.5 || c.MemoryBytes != 256<<20 || c.StorageBytes != 64<<20 {
		return fmt.Errorf("invalid runner reservation")
	}
	if c.Deadline.Before(time.Now()) || c.Deadline.After(time.Now().Add(10*time.Minute)) {
		return fmt.Errorf("invalid runner deadline")
	}
	network := d.Network
	if network == "" {
		network = "fleetops-managed"
	}
	args := []string{"create", "--name", name(c), "--label", "fleetops.workload=" + c.ID, "--label", "fleetops.host=" + c.HostID, "--label", "fleetops.cluster=" + c.ClusterID, "--label", "fleetops.deadline=" + c.Deadline.Format(time.RFC3339Nano), "--restart=no", "--read-only", "--cpus=0.5", "--memory=268435456", "--memory-swap=268435456", "--pids-limit=64", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--network", network, "--log-driver=none", "--tmpfs", "/workload:rw,noexec,nosuid,size=67108864,mode=0700", "--tmpfs", "/var/lib/mysql:ro,noexec,nosuid,size=4096", "--tmpfs", "/var/lib/db-fleet-agent:ro,noexec,nosuid,size=4096", d.Image, "workload-runner", "/workload/request.json"}
	if _, err := d.call(ctx, args...); err != nil {
		return err
	}
	if _, err := d.call(ctx, "start", name(c)); err != nil {
		return err
	}
	data, err := json.Marshal(c)
	if err != nil {
		return err
	}
	if len(data) > 2<<20 {
		return fmt.Errorf("request too large")
	}
	args = []string{"exec", "-i", name(c), "/app/db-fleet-agent", "workload-config", "/workload/request.json"}
	if d.Send != nil {
		return d.Send(ctx, data, args...)
	}
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stdin = bytes.NewReader(data)
	if err = cmd.Run(); err != nil {
		return fmt.Errorf("runner request transfer failed")
	}
	return nil
}

type containerStatus struct {
	ID     string `json:"Id"`
	Config struct{ Labels map[string]string }
	State  struct {
		Running bool
		Status  string
	}
}

func (d *Docker) status(ctx context.Context, c Command) (*containerStatus, error) {
	if c.HostID != d.HostID || !safeID.MatchString(c.ID) {
		return nil, fmt.Errorf("runner ownership mismatch")
	}
	b, err := d.call(ctx, "ps", "-a", "--filter", "name=^/"+name(c)+"$", "--format", "{{.ID}}")
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(string(b)) == "" {
		return nil, nil
	}
	b, err = d.call(ctx, "inspect", name(c))
	if err != nil {
		return nil, err
	}
	var statuses []containerStatus
	if json.Unmarshal(b, &statuses) != nil || len(statuses) != 1 {
		return nil, fmt.Errorf("invalid container status")
	}
	status := statuses[0]
	labels := status.Config.Labels
	if labels["fleetops.workload"] != c.ID || labels["fleetops.host"] != d.HostID || labels["fleetops.cluster"] != c.ClusterID {
		return nil, fmt.Errorf("runner ownership mismatch")
	}
	return &status, nil
}

// Query는 소유권을 확인하고 실행 중 tmpfs의 최신 결과를 읽는다.
func (d *Docker) Query(ctx context.Context, c Command) (bool, bool, *Report, error) {
	status, err := d.status(ctx, c)
	if err != nil {
		return false, false, nil, err
	}
	if status == nil {
		return false, false, nil, nil
	}
	var report *Report
	if status.State.Running {
		if data, e := d.call(ctx, "exec", name(c), "head", "-c", "524289", "/workload/result.json"); e == nil && len(data) <= 512<<10 {
			var r Report
			if json.Unmarshal(data, &r) == nil {
				report = &r
			}
		}
	}
	return true, status.State.Running, report, nil
}

// Cleanup은 소유권과 종료를 다시 확인한 불변 컨테이너 ID만 강제 옵션 없이 제거한다.
func (d *Docker) Cleanup(ctx context.Context, c Command) error {
	status, err := d.status(ctx, c)
	if err != nil || status == nil {
		return err
	}
	if status.State.Running || status.ID == "" {
		return fmt.Errorf("runner not confirmed stopped")
	}
	_, err = d.call(ctx, "rm", status.ID)
	return err
}

// Stop은 먼저 SQL 취소를 요청하며, 저장된 최종 보고가 있을 때만 컨테이너를 종료한다.
func (d *Docker) Stop(ctx context.Context, c Command) error {
	exists, running, _, err := d.Query(ctx, c)
	if err != nil {
		return err
	}
	if !exists || !running {
		return nil
	}
	if c.State != "SUCCEEDED" && c.State != "FAILED" && c.State != "STOPPED" && c.State != "REQUIRES_INSPECTION" {
		_, err = d.call(ctx, "kill", "--signal=USR1", name(c))
		return err
	}
	_, err = d.call(ctx, "stop", "--time=8", name(c))
	return err
}
