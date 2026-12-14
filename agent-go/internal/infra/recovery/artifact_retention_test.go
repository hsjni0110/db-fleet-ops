package recovery

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestRetirementIsScopedAndReplayable(t *testing.T) {
	dir := t.TempDir()
	r := Runner{BackupDirectory: dir, HostID: "host"}
	path := filepath.Join(dir, "owned.sql")
	data := []byte("dump")
	os.WriteFile(path, data, 0600)
	other := filepath.Join(dir, "other.sql")
	os.WriteFile(other, []byte("other"), 0600)
	input := Retirement{ArtifactID: 4, HostID: "host", File: path, Checksum: hash(data)}
	for i := 0; i < 2; i++ {
		result, err := r.Retire(context.Background(), input)
		if err != nil || result["state"] != "DELETED" {
			t.Fatalf("재정리 실패 %v %v", result, err)
		}
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("정리 대상이 남음")
	}
	if _, err := os.Stat(other); err != nil {
		t.Fatal("다른 백업 삭제")
	}
	if _, err := r.Collect(context.Background(), Request{Backup: Backup{TaskID: 4, File: path, Checksum: hash(data), SourceServerUUID: "uuid"}}); err == nil {
		t.Fatal("삭제 뒤 수집 재개")
	}
}
func TestRetirementRejectsForeignHostAndPath(t *testing.T) {
	dir := t.TempDir()
	outside := filepath.Join(t.TempDir(), "external.sql")
	os.WriteFile(outside, []byte("secret"), 0600)
	r := Runner{BackupDirectory: dir, HostID: "host"}
	for _, input := range []Retirement{{ArtifactID: 1, HostID: "foreign", File: outside, Checksum: hash([]byte("secret"))}, {ArtifactID: 1, HostID: "host", File: outside, Checksum: hash([]byte("secret"))}} {
		if _, err := r.Retire(context.Background(), input); err == nil {
			t.Fatal("외부 자원 정리 허용")
		}
	}
	if _, err := os.Stat(outside); err != nil {
		t.Fatal("외부 파일 변경")
	}
}

func TestRetirementInspectionRequiresActualAbsence(t *testing.T) {
	dir := t.TempDir()
	r := Runner{BackupDirectory: dir, HostID: "host"}
	path := filepath.Join(dir, "owned.sql")
	os.WriteFile(path, []byte("dump"), 0600)
	input := Retirement{ArtifactID: 8, HostID: "host", File: path, Checksum: hash([]byte("dump"))}
	os.MkdirAll(r.root(), 0700)
	record, _ := json.Marshal(retirementRecord{Input: input, Archives: []string{}})
	writeSynced(r.retirementPath(8), record)
	if _, err := r.InspectRetirement(input); err == nil {
		t.Fatal("남은 파일을 삭제 완료로 판정")
	}
	os.Remove(path)
	if result, err := r.InspectRetirement(input); err != nil || result["state"] != "DELETED" {
		t.Fatalf("완료 대조 실패 %v %v", result, err)
	}
}

func TestRetirementWaitsForCurrentCollector(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir(), HostID: "host"}
	file := filepath.Join(r.BackupDirectory, "owned.sql")
	os.WriteFile(file, []byte("dump"), 0600)
	lock, err := r.artifactLock(9)
	if err != nil {
		t.Fatal(err)
	}
	released := make(chan struct{})
	go func() { time.Sleep(50 * time.Millisecond); unlockArtifact(lock); close(released) }()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	_, err = r.Retire(ctx, Retirement{ArtifactID: 9, HostID: "host", File: file, Checksum: hash([]byte("dump"))})
	<-released
	if err != nil {
		t.Fatalf("정상 수집과 경합한 정리가 실패 상태로 고착: %v", err)
	}
}
