package runtime

import (
	"context"
	"db-fleetops-agent/internal/port"
	"os"
	"path/filepath"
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
