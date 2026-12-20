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

// Docker는 검증된 PITR 및 관리형 MySQL 프로필만 실행한다.
type Docker struct{ HostID, ManagedNetwork string }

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
	managed := s.ProfileID == "mysql-8.4.13"
	profileValid := s.ProfileID == "" && (s.ImageDigest == "mysql:8.0-debian" || s.ImageDigest == ManagedImage) && s.NetworkMode == "none"
	if managed {
		profileValid = s.ImageDigest == ManagedImage && s.NetworkMode == d.network() && s.RootPassword != "" && s.CPU == "1" && s.MemoryBytes == 1<<30 && regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`).MatchString(s.DatabaseName)
	}
	if d.HostID == "" || s.HostID != d.HostID || !valid.MatchString(s.InstanceID) || !valid.MatchString(s.VolumeID) || s.CommandID == "" || !profileValid {
		return empty, fmt.Errorf("PITR 자원 소유권·프로필 오류")
	}
	name := "fleetops-recovery-" + s.InstanceID
	if managed {
		name = "fleetops-db-" + s.InstanceID
	}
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
	if managed {
		return d.ensureManaged(ctx, s, name, volume, labels)
	}
	args := append([]string{"run", "-d", "--name", name}, labels...)
	if s.ImageDigest == "mysql:8.0-debian" {
		args = append(args, "--platform", "linux/amd64")
	}
	args = append(args, "--label", "db-fleetops.recovery=true", "--network", "none", "--memory", fmt.Sprint(s.MemoryBytes), "--cpus", s.CPU, "--mount", "type=volume,source="+volume+",target=/var/lib/mysql", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE="+s.DatabaseName, s.ImageDigest)
	if s.ImageDigest == ManagedImage {
		// 신규 8.4 복구본은 격리를 유지하면서 전환 이후 백업·복제를 이어갈 기반을 갖춘다.
		args = append(args, "--server-id=1", "--log-bin=mysql-bin", "--binlog-format=ROW", "--gtid-mode=ON", "--enforce-gtid-consistency=ON", "--sync-binlog=1", "--innodb-flush-log-at-trx-commit=1")
	} else {
		args = append(args, "--skip-log-bin")
	}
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
	if (r.VolumeID != "" && volume != r.VolumeID) || (r.CommandID != "" && l["db-fleetops.command-id"] != r.CommandID) {
		return empty, fmt.Errorf("중앙 소유 기록과 자원이 다릅니다")
	}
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

// 생성 명령·호스트·볼륨의 중앙 식별을 대조하고 참조 컨테이너가 없어야 삭제한다.
func (d *Docker) RemoveVolume(ctx context.Context, r port.InstanceRef) error {
	if r.HostID != d.HostID || r.InstanceID == "" || r.VolumeID == "" || r.CommandID == "" {
		return fmt.Errorf("볼륨 소유 근거 필수")
	}
	name := "fleetops-volume-" + r.VolumeID
	raw, err := command(ctx, "volume", "inspect", name)
	if err != nil {
		return err
	}
	var rows []struct{ Labels map[string]string }
	if json.Unmarshal(raw, &rows) != nil || len(rows) != 1 {
		return fmt.Errorf("볼륨 조회 오류")
	}
	labels := rows[0].Labels
	if labels["db-fleetops.host-id"] != r.HostID || labels["db-fleetops.instance-id"] != r.InstanceID || labels["db-fleetops.volume-id"] != r.VolumeID || labels["db-fleetops.command-id"] != r.CommandID {
		return fmt.Errorf("외부 볼륨 삭제 금지")
	}
	refs, err := command(ctx, "ps", "-a", "--filter", "volume="+name, "--format", "{{.ID}}")
	if err != nil {
		return err
	}
	if strings.TrimSpace(string(refs)) != "" {
		return fmt.Errorf("참조 중 볼륨 삭제 금지")
	}
	_, err = command(ctx, "volume", "rm", name)
	return err
}
