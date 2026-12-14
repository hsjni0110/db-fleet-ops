package recovery

import (
	"bytes"
	"context"
	"db-fleetops-agent/internal/infra/backup"
	"db-fleetops-agent/internal/infra/restore"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// 실제 MySQL과 기존 Runner를 사용하는 회귀이며 플랫폼 수용 태스크에서만 실행한다.
func TestFoundationRecoveryIntegration(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("platformAcceptanceTest 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Minute)
	defer cancel()
	name := fmt.Sprintf("fleetops-foundation-source-%d", time.Now().UnixNano())
	_, err := docker(ctx, nil, "run", "-d", "--name", name, "--network", os.Getenv("FOUNDATION_NETWORK"), "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE=foundation", "--platform", "linux/amd64", "mysql:8.0-debian", "--server-id=71", "--log-bin=mysql-bin", "--binlog-format=ROW")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { docker(context.Background(), nil, "rm", "-f", "-v", name) })
	var ready bool
	for i := 0; i < 90; i++ {
		if err = mysqlReady(ctx, name, "foundation"); err == nil {
			ready = true
			break
		}
		time.Sleep(time.Second)
	}
	if !ready {
		t.Fatal("원본 MySQL 시작 실패")
	}
	if _, err = mysql(ctx, name, "foundation", "CREATE TABLE stock(id INT PRIMARY KEY, quantity INT); INSERT INTO stock VALUES(1,10)", nil); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	dump, err := backup.NewMySQLDumpRunner(true).Run(ctx, backup.MySQLDumpRequest{Host: name, Port: 3306, Username: "root", DatabaseName: "foundation", BackupDirectory: dir})
	if err != nil {
		var stderr bytes.Buffer
		probe := exec.CommandContext(ctx, "mysqldump", "-h"+name, "-uroot", "--single-transaction", "--routines", "--triggers", "--events", "--set-gtid-purged=OFF", "--source-data=2", "foundation")
		probe.Stderr = &stderr
		probe.Run()
		t.Fatalf("%v; 테스트 덤프 진단: %s", err, stderr.String())
	}
	time.Sleep(1100 * time.Millisecond)
	if _, err = mysql(ctx, name, "foundation", "INSERT INTO stock VALUES(2,20)", nil); err != nil {
		t.Fatal(err)
	}
	point := time.Now().UTC().Format(time.RFC3339Nano)
	time.Sleep(1100 * time.Millisecond)
	if _, err = mysql(ctx, name, "foundation", "DELETE FROM stock", nil); err != nil {
		t.Fatal(err)
	}
	id := fmt.Sprintf("%08x-1234-1234-1234-123456789abc", uint32(time.Now().UnixNano()))
	candidateName, _ := candidate(id)
	t.Cleanup(func() {
		docker(context.Background(), nil, "rm", "-f", "-v", candidateName)
		docker(context.Background(), nil, "volume", "rm", "fleetops-volume-"+id)
	})
	runtime := &runtimeadapter.Docker{HostID: "foundation-host"}
	runner := Runner{BackupDirectory: dir, Runtime: runtime, HostID: "foundation-host"}
	if dump.Scope != "SCHEMA" {
		t.Fatal("단일 스키마 범위 누락")
	}
	req := Request{Action: "plan", DatabaseID: 77, DatabaseName: "foundation", Schema: "foundation", Host: name, Port: 3306, Username: "root", Purpose: "INSPECT", IncidentAt: point, CandidateID: id, Backup: Backup{JobID: 101, TaskID: 102, File: dump.BackupFile, Checksum: dump.ChecksumSHA256, SourceServerUUID: dump.SourceServerUUID, CreatedAt: dump.CreatedAt, Position: Position{File: dump.BinlogPosition.File, Position: int(dump.BinlogPosition.Position)}, Tables: map[string]int64{"stock": 1}, Rules: []Rule{{Code: "stock", Name: "재고 음수 금지", Query: "SELECT COUNT(*) FROM stock WHERE quantity < 0", TimeoutMillis: 1000}}}}
	plan, err := runner.Execute(ctx, req)
	if err != nil {
		t.Fatal(err)
	}
	encodedPlan, _ := json.Marshal(plan)
	t.Logf("plan=%s", encodedPlan)
	if err := json.Unmarshal(encodedPlan, &req.Plan); err != nil {
		t.Fatal(err)
	}
	// 이전 Docker 생성 경로와 새 Runtime 경로에 동일 덤프/아카이브/목표 시점을 적용한다.
	legacyName := candidateName + "-baseline"
	if _, err := docker(ctx, nil, "run", "-d", "--name", legacyName, "--network", "none", "--platform", "linux/amd64", "--memory", "1g", "--cpus", "1", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE=foundation", recoveryImage, "--skip-log-bin"); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { docker(context.Background(), nil, "rm", "-f", "-v", legacyName) })
	ready = false
	for i := 0; i < 90; i++ {
		if err := mysqlReady(ctx, legacyName, req.Schema); err == nil {
			ready = true
			break
		}
		time.Sleep(time.Second)
	}
	if !ready {
		t.Fatal("기준 복구 MySQL 시작 실패")
	}
	data, err := runner.backupFile(req.Backup)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := mysql(ctx, legacyName, req.Schema, "", data); err != nil {
		t.Fatal(err)
	}
	archive, err := runner.artifacts(ctx, req)
	if err != nil {
		t.Fatal(err)
	}
	if err := runner.replay(ctx, legacyName, req, archive); err != nil {
		t.Fatal(err)
	}
	baseline, err := verify(ctx, legacyName, req)
	if err != nil {
		t.Fatal(err)
	}
	baselineChecks, _ := json.Marshal(baseline["checks"])
	for _, action := range []string{"restore", "replay", "verify"} {
		req.Action = action
		result, err := runner.Execute(ctx, req)
		if err != nil || result["error"] != nil || result["invalidated"] == true {
			t.Fatalf("%s: %v %v", action, result, err)
		}
		encoded, _ := json.Marshal(result)
		t.Logf("%s=%s", action, encoded)
		if action == "verify" {
			checks, _ := json.Marshal(result["checks"])
			if string(checks) != string(baselineChecks) {
				t.Fatalf("기존 경로 대비 검증 결과 변경: %s / %s", baselineChecks, checks)
			}
		}
		if result["candidateId"] != id {
			t.Fatal("기존 복구 ID 변경")
		}
	}
	rows, err := mysql(ctx, candidateName, "foundation", "SELECT SUM(quantity),COUNT(*) FROM stock", nil)
	if err != nil || strings.TrimSpace(string(rows)) != "30\t2" {
		t.Fatalf("복구 시점 불일치 %s %v", rows, err)
	}
	original, _ := mysql(ctx, name, "foundation", "SELECT COUNT(*) FROM stock", nil)
	if strings.TrimSpace(string(original)) != "0" {
		t.Fatal("원본 변경")
	}
	restored, err := restore.NewMySQLRestoreRunner().Run(ctx, restore.MySQLRestoreRequest{Host: name, Port: 3306, Username: "root", BackupFile: dump.BackupFile, ExpectedChecksumSHA256: dump.ChecksumSHA256, TemporaryDatabaseName: "foundation_check", Cleanup: true})
	if err != nil || restored.Status != "RESTORED" {
		t.Fatalf("임시 스키마 복원: %+v %v", restored, err)
	}
	resource, err := runtime.Inspect(ctx, port.InstanceRef{HostID: "foundation-host", InstanceID: id, RuntimeID: candidateName})
	if err != nil {
		t.Fatal(err)
	}
	ref := port.InstanceRef{HostID: "foundation-host", InstanceID: id, RuntimeID: resource.RuntimeID}
	if err := runtime.Stop(ctx, ref); err != nil {
		t.Fatal(err)
	}
	if err := runtime.Remove(ctx, ref); err != nil {
		t.Fatal(err)
	}
	if _, err := docker(ctx, nil, "volume", "inspect", "fleetops-volume-"+id); err != nil {
		t.Fatal("컨테이너 제거가 볼륨을 삭제함")
	}
	t.Log("runtimeRemoved=true volumeRetained=true backupScope=SCHEMA")
	t.Log("backupJobId=101 backupTaskId=102 databaseId=77 restoredSum=30 restoredRows=2 originalRows=0")
}
