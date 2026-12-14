package runtime

import (
	"archive/tar"
	"bytes"
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
	"os/exec"
	"strconv"
	"strings"
)

const ManagedImage = "mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902"

func (d *Docker) network() string {
	if d.ManagedNetwork != "" {
		return d.ManagedNetwork
	}
	return "fleetops-managed"
}
func (d *Docker) ensureManaged(ctx context.Context, s port.InstanceSpec, name, volume string, labels []string) (port.RuntimeInstance, error) {
	result := port.RuntimeInstance{RuntimeID: name, VolumeID: s.VolumeID, State: "REQUIRES_INSPECTION", Created: true}
	args := append([]string{"create", "--name", name}, labels...)
	serverID := s.ServerID
	if serverID == 0 {
		serverID = 1
	}
	if !s.InternalOnly {
		args = append(args, "--publish", "127.0.0.1::3306")
	}
	args = append(args, "--network", d.network(), "--restart=no", "--memory", fmt.Sprint(s.MemoryBytes), "--cpus", s.CPU,
		"--mount", "type=volume,source="+volume+",target=/var/lib/mysql",
		"-e", "MYSQL_ROOT_PASSWORD_FILE=/run/fleetops-root", "-e", "MYSQL_DATABASE="+s.DatabaseName, s.ImageDigest,
		fmt.Sprintf("--server-id=%d", serverID), "--gtid-mode=ON", "--enforce-gtid-consistency=ON", "--log-bin=mysql-bin", "--binlog-format=ROW", "--sync-binlog=1", "--innodb-flush-log-at-trx-commit=1")
	out, err := command(ctx, args...)
	if err != nil {
		return result, err
	}
	result.RuntimeID = strings.TrimSpace(string(out))
	// Docker daemon과 Agent의 파일 경로가 달라도 stdin tar로 비밀을 전달한다.
	var archive bytes.Buffer
	writer := tar.NewWriter(&archive)
	if err = writer.WriteHeader(&tar.Header{Name: "fleetops-root", Mode: 0600, Size: int64(len(s.RootPassword))}); err != nil {
		return result, err
	}
	if _, err = writer.Write([]byte(s.RootPassword)); err != nil {
		return result, err
	}
	if err = writer.Close(); err != nil {
		return result, err
	}
	copy := exec.CommandContext(ctx, "docker", "cp", "-", result.RuntimeID+":/run/")
	copy.Stdin = &archive
	if err = copy.Run(); err != nil {
		return result, fmt.Errorf("초기화 비밀 파일 전달 실패")
	}
	if _, err = command(ctx, "start", result.RuntimeID); err != nil {
		return result, err
	}
	if s.InternalOnly {
		result.State = "running"
		return result, nil
	}
	out, err = command(ctx, "port", result.RuntimeID, "3306/tcp")
	if err != nil {
		return result, err
	}
	endpoint := strings.TrimSpace(string(out))
	if !strings.HasPrefix(endpoint, "127.0.0.1:") || strings.Contains(endpoint, "\n") {
		return result, fmt.Errorf("허용되지 않은 공개 접속점")
	}
	result.PublishedPort, err = strconv.Atoi(strings.TrimPrefix(endpoint, "127.0.0.1:"))
	if err != nil {
		return result, err
	}
	result.State = "running"
	return result, nil
}
