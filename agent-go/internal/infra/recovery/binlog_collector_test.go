package recovery

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"hash/crc32"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// 부분 이벤트와 미완료 트랜잭션을 확정 경계에 포함하는 회귀를 막는다.
func TestCollectorNeverPublishesPartialTransaction(t *testing.T) {
	raw := []byte{0xfe, 'b', 'i', 'n'}
	event := func(kind byte, size int) {
		pos := len(raw)
		e := make([]byte, size)
		e[4] = kind
		binary.LittleEndian.PutUint32(e[9:13], uint32(size))
		binary.LittleEndian.PutUint32(e[13:17], uint32(pos+size))
		binary.LittleEndian.PutUint32(e[size-4:], crc32.ChecksumIEEE(e[:size-4]))
		raw = append(raw, e...)
	}
	event(15, 24)
	event(33, 30)
	event(16, 27)
	event(33, 30)
	decoded := "# at 28\n# GTID transaction_length=57\n# original_commit_timestamp=1000000\nCOMMIT/*!*/;\n# at 85\n# GTID transaction_length=90\n# original_commit_timestamp=2000000\n"
	end, _, err := committedBoundary(raw, decoded, 28)
	if err != nil || end != 85 {
		t.Fatalf("미완료 거래가 확정됨 end=%d err=%v", end, err)
	}
	raw = append(raw, 1, 2, 3)
	end, _, err = committedBoundary(raw, decoded, 28)
	if err != nil || end != 85 {
		t.Fatalf("부분 이벤트가 경계를 전진시킴 end=%d err=%v", end, err)
	}
	raw[48] ^= 1
	if _, _, err = committedBoundary(raw, decoded, 28); err == nil {
		t.Fatal("손상 이벤트 허용")
	}
}

func TestPublishedArchiveSurvivesUnreportedRestart(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir()}
	m := manifest{ServerUUID: "source", CapturedAt: "2026-12-13T00:00:00Z", Logs: []logFile{{Name: "binlog.000001", Checksum: hash([]byte("durable")), Start: 4, End: 7}}}
	published, err := r.publishArchive(m, map[string][]byte{"binlog.000001": []byte("durable")})
	if err != nil {
		t.Fatal(err)
	}
	// metadata에 게시하지 않은 채 새 실행기로 같은 파일을 다시 확정한다.
	restarted := Runner{BackupDirectory: r.BackupDirectory}
	again, err := restarted.publishArchive(m, map[string][]byte{"binlog.000001": []byte("durable")})
	if err != nil || published.ID != again.ID || published.ID == "" {
		t.Fatalf("중복 게시: %s %s %v", published.ID, again.ID, err)
	}
	path := filepath.Join(r.root(), published.ID, "binlog.000001")
	if err = os.WriteFile(path, []byte("corrupt"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = restarted.publishArchive(m, map[string][]byte{"binlog.000001": []byte("durable")}); err == nil {
		t.Fatal("기존 확정 파일의 손상 은폐")
	}
}

func TestStoredArchiveNeverFallsBackToLiveSource(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir()}
	_, err := r.Execute(context.Background(), Request{Action: "catalog", ArchiveID: "archive-123", Host: "unreachable", Port: 1})
	if err == nil || !strings.Contains(err.Error(), "아카이브 조회 실패") {
		t.Fatalf("저장 근거 오류 대신 원본 접속: %v", err)
	}
}

func TestSourceUnavailablePreservesVerifiedStoredBoundary(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir()}
	file := filepath.Join(r.BackupDirectory, "base.sql")
	os.WriteFile(file, []byte("dump"), 0600)
	backup := Backup{TaskID: 8, File: file, Checksum: hash([]byte("dump")), SourceServerUUID: "uuid"}
	data := []byte("archived")
	m, err := r.publishArchive(manifest{Backup: backup, ServerUUID: "uuid", CapturedAt: "2026-12-13T00:00:00Z", Logs: []logFile{{Name: "bin.000001", Start: 4, End: 8, Checksum: hash(data)}}}, map[string][]byte{"bin.000001": data})
	if err != nil {
		t.Fatal(err)
	}
	encoded, _ := json.Marshal(m)
	os.WriteFile(filepath.Join(r.root(), "protection-8.json"), encoded, 0600)
	got, err := r.Collect(context.Background(), Request{Host: "127.0.0.1", Port: 1, Backup: backup})
	if err == nil || got.ArchiveID != m.ID || got.Confirmed.Position != 8 {
		t.Fatalf("검증된 이전 확정점 유실: %+v %v", got, err)
	}
	os.WriteFile(filepath.Join(r.root(), m.ID, "bin.000001"), []byte("corrupt"), 0600)
	got, err = r.Collect(context.Background(), Request{Host: "127.0.0.1", Port: 1, Backup: backup})
	if err == nil || got.ArchiveID != "" {
		t.Fatal("손상 아카이브를 확정 구간으로 유지")
	}
}

func TestCollectorCrashNeverAdvancesPublication(t *testing.T) {
	files := map[string][]byte{"bin.000001": []byte("durable transaction A")}
	m := manifest{Logs: []logFile{{Name: "bin.000001", Start: 4, End: 21, Checksum: hash(files["bin.000001"])}}}
	if root := os.Getenv("FLEETOPS_PUBLICATION_CRASH_ROOT"); root != "" {
		r := Runner{BackupDirectory: root, publicationBarrier: func(phase string) {
			if phase == os.Getenv("FLEETOPS_PUBLICATION_CRASH_PHASE") {
				os.Exit(27)
			}
		}}
		if _, err := r.publishArchive(m, files); err != nil {
			t.Fatal(err)
		}
		t.Fatal("종료 경계 미도달")
	}
	for _, phase := range []string{"FILES_SYNCED", "RENAMED", "PUBLISHED"} {
		t.Run(phase, func(t *testing.T) {
			root := t.TempDir()
			cmd := exec.Command(os.Args[0], "-test.run=^TestCollectorCrashNeverAdvancesPublication$")
			cmd.Env = append(os.Environ(), "FLEETOPS_PUBLICATION_CRASH_ROOT="+root, "FLEETOPS_PUBLICATION_CRASH_PHASE="+phase)
			err := cmd.Run()
			if exit, ok := err.(*exec.ExitError); !ok || exit.ExitCode() != 27 {
				t.Fatalf("프로세스 종료 실패 %v", err)
			}
			r := Runner{BackupDirectory: root}
			before, _ := filepath.Glob(filepath.Join(r.root(), "archive-*"))
			expected := 0
			if phase != "FILES_SYNCED" {
				expected = 1
			}
			if len(before) != expected {
				t.Fatal("미확정 파일을 게시하거나 확정 파일 유실")
			}
			first, err := r.publishArchive(m, files)
			if err != nil {
				t.Fatal(err)
			}
			second, err := r.publishArchive(m, files)
			if err != nil || first.ID != second.ID {
				t.Fatal("재시작 중복 게시")
			}
			after, _ := filepath.Glob(filepath.Join(r.root(), "archive-*"))
			if len(after) != 1 {
				t.Fatal("중복 아카이브")
			}
		})
	}
}

func TestProtectedArchiveUsesImmutableOriginInsteadOfCurrentEndpoint(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir()}
	file := filepath.Join(r.BackupDirectory, "base.sql")
	os.WriteFile(file, []byte("dump"), 0600)
	backup := Backup{ArtifactID: 7, TaskID: 7, File: file, Checksum: hash([]byte("dump")), SourceServerUUID: "original-uuid"}
	m, err := r.publishArchive(manifest{DatabaseID: 1, DatabaseName: "old label", Schema: "orders", Host: "old-host", Port: 3306, Backup: backup}, map[string][]byte{})
	if err != nil {
		t.Fatal(err)
	}
	req := Request{DatabaseID: 1, DatabaseName: "new label", Schema: "orders", Host: "new-host", Port: 3307, Backup: backup}
	if _, err = r.storedArchive(req, m.ID); err != nil {
		t.Fatalf("불변 출처 대신 현재 주소에 종속: %v", err)
	}
	req.Backup.SourceServerUUID = "different-uuid"
	if _, err = r.storedArchive(req, m.ID); err == nil {
		t.Fatal("다른 출처로 교체 허용")
	}
}

func TestStoredManifestCannotChangeItsClaimedBoundary(t *testing.T) {
	r := Runner{BackupDirectory: t.TempDir()}
	file := filepath.Join(r.BackupDirectory, "base.sql")
	os.WriteFile(file, []byte("dump"), 0600)
	backup := Backup{ArtifactID: 9, TaskID: 9, File: file, Checksum: hash([]byte("dump")), SourceServerUUID: "original"}
	m, err := r.publishArchive(manifest{Backup: backup, CapturedAt: "2026-12-01T00:00:00Z"}, map[string][]byte{})
	if err != nil {
		t.Fatal(err)
	}
	m.CapturedAt = "2026-12-31T00:00:00Z"
	encoded, _ := json.Marshal(m)
	os.WriteFile(filepath.Join(r.root(), m.ID, "manifest.json"), encoded, 0600)
	if _, err = r.storedArchive(Request{Backup: backup}, m.ID); err == nil {
		t.Fatal("기준점 근거 변경을 원래 아카이브로 수용")
	}
}
