package runtime

import (
	"context"
	"db-fleetops-agent/internal/port"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestForeignContainerCannotBeStopped(t *testing.T) {
	dir := t.TempDir()
	script := "#!/bin/sh\nif [ \"$1\" = inspect ]; then echo '[{\"Id\":\"foreign\",\"Config\":{\"Labels\":{}},\"State\":{\"Status\":\"running\"}}]'; else echo changed >> '" + dir + "/changed'; fi\n"
	if err := os.WriteFile(filepath.Join(dir, "docker"), []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	d := Docker{HostID: "host"}
	if err := d.Stop(context.Background(), port.InstanceRef{HostID: "host", InstanceID: "i", RuntimeID: "foreign"}); err == nil {
		t.Fatal("외부 컨테이너 중지 허용")
	}
	if _, err := os.Stat(filepath.Join(dir, "changed")); !os.IsNotExist(err) {
		t.Fatal("외부 변경 발생")
	}
}

func TestEnsureRefusesExistingVolumeBeforeContainerCreation(t *testing.T) {
	dir := t.TempDir()
	script := "#!/bin/sh\ncase \"$1 $2\" in\n'ps -a') exit 0;;\n'volume ls') echo fleetops-volume-existing;;\n*) echo changed >> '" + dir + "/changed';;\nesac\n"
	if err := os.WriteFile(filepath.Join(dir, "docker"), []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	d := Docker{HostID: "host"}
	_, err := d.Ensure(context.Background(), port.InstanceSpec{CommandID: "command", HostID: "host", InstanceID: "12345678-1234-1234-1234-123456789abc", VolumeID: "12345678-1234-1234-1234-123456789abc", ImageDigest: "mysql:8.0-debian", NetworkMode: "none"})
	if err == nil {
		t.Fatal("기존 볼륨 재사용 허용")
	}
	if _, err := os.Stat(filepath.Join(dir, "changed")); !os.IsNotExist(err) {
		t.Fatal("기존 볼륨 변경 발생")
	}
}

func TestFailedStartReturnsRetainedVolume(t *testing.T) {
	dir := t.TempDir()
	script := "#!/bin/sh\ncase \"$1 $2\" in\n'ps -a'|'volume ls') exit 0;;\n'volume create') echo created;;\n'run -d') exit 1;;\nesac\n"
	if err := os.WriteFile(filepath.Join(dir, "docker"), []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	d := Docker{HostID: "host"}
	id := "12345678-1234-1234-1234-123456789abc"
	result, err := d.Ensure(context.Background(), port.InstanceSpec{CommandID: "command", HostID: "host", InstanceID: id, VolumeID: id, ImageDigest: "mysql:8.0-debian", NetworkMode: "none", CPU: "1", MemoryBytes: 1 << 30})
	if err == nil || result.VolumeID != id || result.State != "REQUIRES_INSPECTION" {
		t.Fatalf("실패 후 보존 자원 누락: %+v %v", result, err)
	}
}

func TestManagedCreateUsesSecretFileAndLocalPublishedPort(t *testing.T) {
	dir := t.TempDir()
	script := "#!/bin/sh\necho \"$*\" >> '" + dir + "/commands'\ncase \"$1\" in\nps) exit 0;;\nvolume) [ \"$2\" = ls ] && exit 0; echo created;;\ncreate) echo container-id;;\ncp) /bin/cat >/dev/null;;\nport) echo 127.0.0.1:33123;;\nesac\n"
	os.WriteFile(filepath.Join(dir, "docker"), []byte(script), 0700)
	t.Setenv("PATH", dir)
	id := "12345678-1234-1234-1234-123456789abc"
	d := Docker{HostID: "host"}
	result, err := d.Ensure(context.Background(), port.InstanceSpec{CommandID: "job-1", HostID: "host", InstanceID: id, VolumeID: id, ProfileID: "mysql-8.4.13", ImageDigest: "mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902", NetworkMode: "fleetops-managed", CPU: "1", MemoryBytes: 1 << 30, DatabaseName: "orders", RootPassword: "not-in-command-line"})
	if err != nil {
		t.Fatal(err)
	}
	if result.PublishedPort != 33123 {
		t.Fatal("로컬 접속점 누락")
	}
	data, _ := os.ReadFile(filepath.Join(dir, "commands"))
	if !strings.Contains(string(data), "127.0.0.1::3306") || strings.Contains(string(data), "not-in-command-line") {
		t.Fatal("접속 범위 또는 비밀 전달 오류")
	}
}
