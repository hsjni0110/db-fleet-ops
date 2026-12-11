package runtime

import (
	"context"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
)

// Docker는 격리된 PITR 프로필만 실행한다. 네트워크/계정 프로필 확장은 실제 구축 단계에서 추가한다.
type Docker struct{ HostID string }

func command(ctx context.Context, args ...string) ([]byte, error) {
	out, err := exec.CommandContext(ctx, "docker", args...).Output()
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("Agent 실행 오류 · Docker·복구 DB 연결 및 권한 확인 필요 (%s)", args[0])
	}
	return out, nil
}
func DaemonIdentity(ctx context.Context) (string, error) {
	out, err := command(ctx, "info", "--format", "{{.ID}}")
	return strings.TrimSpace(string(out)), err
}
func (d *Docker) Ensure(ctx context.Context, s port.InstanceSpec) (port.RuntimeInstance, error) {
	empty := port.RuntimeInstance{}
	valid := regexp.MustCompile(`^[a-f0-9-]{36}$`)
	if d.HostID == "" || s.HostID != d.HostID || !valid.MatchString(s.InstanceID) || !valid.MatchString(s.VolumeID) || s.CommandID == "" || s.ImageDigest != "mysql:8.0-debian" || s.NetworkMode != "none" {
		return empty, fmt.Errorf("PITR 자원 소유권·프로필 오류")
	}
	name := "fleetops-recovery-" + s.InstanceID
	// 같은 이름이 남아 있어도 복원 SQL을 자동 재실행하지 않는다.
	ids, err := command(ctx, "ps", "-a", "--filter", "name=^/"+name+"$", "--format", "{{.ID}}")
	if err != nil {
		return empty, err
	}
	if strings.TrimSpace(string(ids)) != "" {
		return empty, fmt.Errorf("기존 복구 자원 발견 · 실행 지점 확인 필요")
	}
	volume := "fleetops-volume-" + s.VolumeID
	volumes, err := command(ctx, "volume", "ls", "--filter", "name=^"+volume+"$", "--format", "{{.Name}}")
	if err != nil {
		return empty, err
	}
	if strings.TrimSpace(string(volumes)) != "" {
		return empty, fmt.Errorf("기존 복구 볼륨 발견 · 재사용 금지")
	}
	labels := []string{"--label", "db-fleetops.host-id=" + s.HostID, "--label", "db-fleetops.instance-id=" + s.InstanceID, "--label", "db-fleetops.volume-id=" + s.VolumeID, "--label", "db-fleetops.command-id=" + s.CommandID}
	if _, err = command(ctx, append(append([]string{"volume", "create"}, labels...), volume)...); err != nil {
		return port.RuntimeInstance{VolumeID: s.VolumeID, State: "UNKNOWN"}, err
	}
	args := append([]string{"run", "-d", "--name", name}, labels...)
	args = append(args, "--label", "db-fleetops.recovery=true", "--network", "none", "--platform", "linux/amd64", "--memory", fmt.Sprint(s.MemoryBytes), "--cpus", s.CPU, "--mount", "type=volume,source="+volume+",target=/var/lib/mysql", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE="+s.DatabaseName, s.ImageDigest, "--skip-log-bin")
	out, err := command(ctx, args...)
	if err != nil {
		return port.RuntimeInstance{RuntimeID: name, VolumeID: s.VolumeID, State: "REQUIRES_INSPECTION", Created: true}, err
	}
	return port.RuntimeInstance{RuntimeID: strings.TrimSpace(string(out)), VolumeID: s.VolumeID, State: "running", Created: true}, nil
}
func (d *Docker) Inspect(ctx context.Context, r port.InstanceRef) (port.RuntimeInstance, error) {
	empty := port.RuntimeInstance{}
	if d.HostID == "" || r.HostID != d.HostID || r.InstanceID == "" || r.RuntimeID == "" {
		return empty, fmt.Errorf("자원 소유권 불일치")
	}
	out, err := command(ctx, "inspect", r.RuntimeID)
	if err != nil {
		return empty, err
	}
	var rows []struct {
		ID     string `json:"Id"`
		Config struct{ Labels map[string]string }
		State  struct{ Status string }
		Mounts []struct{ Name, Destination string }
	}
	if json.Unmarshal(out, &rows) != nil || len(rows) != 1 {
		return empty, fmt.Errorf("자원 조회 형식 오류")
	}
	v := rows[0]
	l := v.Config.Labels
	if l["db-fleetops.host-id"] != r.HostID || l["db-fleetops.instance-id"] != r.InstanceID || l["db-fleetops.command-id"] == "" {
		return empty, fmt.Errorf("외부 자원 변경 금지")
	}
	volume := l["db-fleetops.volume-id"]
	found := false
	for _, m := range v.Mounts {
		if m.Destination == "/var/lib/mysql" && m.Name == "fleetops-volume-"+volume {
			found = true
		}
	}
	if !found || volume == "" {
		return empty, fmt.Errorf("자원 볼륨 불일치")
	}
	return port.RuntimeInstance{RuntimeID: v.ID, VolumeID: volume, State: v.State.Status}, nil
}
func (d *Docker) Stop(ctx context.Context, r port.InstanceRef) error {
	v, err := d.Inspect(ctx, r)
	if err != nil {
		return err
	}
	_, err = command(ctx, "stop", v.RuntimeID)
	return err
}
func (d *Docker) Remove(ctx context.Context, r port.InstanceRef) error {
	v, err := d.Inspect(ctx, r)
	if err != nil {
		return err
	}
	if v.State == "running" {
		return fmt.Errorf("실행 중 자원 제거 금지")
	}
	_, err = command(ctx, "rm", v.RuntimeID)
	return err
}
