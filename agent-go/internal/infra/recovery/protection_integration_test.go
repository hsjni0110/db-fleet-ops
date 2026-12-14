package recovery

import (
	"bytes"
	"context"
	"db-fleetops-agent/internal/infra/backup"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestProtectionCollectionIntegration(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("실제 Docker 플랫폼 수용 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	name := fmt.Sprintf("fleetops-protection-%d", time.Now().UnixNano())
	_, err := docker(ctx, nil, "run", "-d", "--name", name, "--network", os.Getenv("FOUNDATION_NETWORK"), "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE=orders", "mysql:8.4.13", "--server-id=81", "--log-bin=mysql-bin", "--binlog-format=ROW", "--gtid-mode=ON", "--enforce-gtid-consistency=ON")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { docker(context.Background(), nil, "rm", "-f", "-v", name) })
	ready := false
	for i := 0; i < 90; i++ {
		if mysqlReady(ctx, name, "orders") == nil {
			ready = true
			break
		}
		time.Sleep(time.Second)
	}
	if !ready {
		t.Fatal("원본 시작 실패")
	}
	if _, err = mysql(ctx, name, "orders", "CREATE TABLE stock(id INT PRIMARY KEY,quantity INT); INSERT INTO stock VALUES(1,10)", nil); err != nil {
		t.Fatal(err)
	}
	source, _ := mysql(ctx, name, "orders", "SELECT @@server_uuid", nil)
	t.Run("dumpSessionRejectsSourceChangedAfterProbe", func(t *testing.T) {
		toolsDir := t.TempDir()
		os.WriteFile(filepath.Join(toolsDir, "mysql"), []byte("#!/bin/sh\ncase \"$*\" in *VERSION*) echo 8.4.13;; *) echo 11111111-1111-1111-1111-111111111111;; esac\n"), 0700)
		t.Setenv("PATH", toolsDir+string(os.PathListSeparator)+os.Getenv("PATH"))
		result, e := backup.NewMySQLDumpRunner(true).Run(ctx, backup.MySQLDumpRequest{Protection: true, ExpectedServerUUID: "11111111-1111-1111-1111-111111111111", Host: name, Port: 3306, Username: "root", DatabaseName: "orders", BackupDirectory: t.TempDir()})
		if e == nil || result.SourceBound {
			t.Fatal("사전 관측과 다른 실제 덤프 세션 출처 허용")
		}
	})
	dir := t.TempDir()
	dump, err := backup.NewMySQLDumpRunner(true).Run(ctx, backup.MySQLDumpRequest{Protection: true, ExpectedServerUUID: strings.TrimSpace(string(source)), Host: name, Port: 3306, Username: "root", DatabaseName: "orders", BackupDirectory: dir})
	if err != nil {
		t.Fatal(err)
	}
	if !dump.SourceBound || !strings.HasPrefix(dump.ServerVersion, "8.4.") {
		t.Fatal("출처·버전 근거 누락")
	}
	req := Request{DatabaseID: 81, DatabaseName: "orders", Schema: "orders", Host: name, Port: 3306, Username: "root", Backup: Backup{ArtifactID: 81, JobID: 81, TaskID: 81, File: dump.BackupFile, Checksum: dump.ChecksumSHA256, CreatedAt: dump.CreatedAt, SourceServerUUID: dump.SourceServerUUID, Position: Position{File: dump.BinlogPosition.File, Position: int(dump.BinlogPosition.Position)}, Tables: map[string]int64{"stock": 1}}}
	r := Runner{BackupDirectory: dir, HostID: "protection-host", Runtime: &runtimeadapter.Docker{HostID: "protection-host"}}
	req.Backup.ServerVersion = dump.ServerVersion
	req.CandidateID = fmt.Sprintf("%08x-1234-1234-1234-123456789abc", uint32(time.Now().UnixNano()))
	candidateName, _ := candidate(req.CandidateID)
	t.Cleanup(func() {
		docker(context.Background(), nil, "rm", "-f", candidateName)
		docker(context.Background(), nil, "volume", "rm", "fleetops-volume-"+req.CandidateID)
	})
	verified, err := r.VerifyDump(ctx, req)
	if err != nil || verified.Tables["stock"] != 1 {
		t.Fatalf("격리 백업 검증 실패 %+v %v", verified, err)
	}
	sourceRows, err := mysql(ctx, name, "orders", "SELECT COUNT(*) FROM stock", nil)
	if err != nil || strings.TrimSpace(string(sourceRows)) != "1" {
		t.Fatal("검증 중 원본 변경")
	}

	if _, err = mysql(ctx, name, "orders", "INSERT INTO stock VALUES(2,20)", nil); err != nil {
		t.Fatal(err)
	}
	t.Run("downloadRejectsDifferentServerDespiteMatchingPositions", func(t *testing.T) {
		foreign := name + "-foreign"
		if _, e := docker(ctx, nil, "run", "-d", "--name", foreign, "--network", os.Getenv("FOUNDATION_NETWORK"), "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE=orders", "mysql:8.4.13", "--server-id=81", "--log-bin=mysql-bin", "--binlog-format=ROW", "--gtid-mode=ON", "--enforce-gtid-consistency=ON"); e != nil {
			t.Fatal(e)
		}
		defer docker(context.Background(), nil, "rm", "-f", "-v", foreign)
		for i := 0; i < 90; i++ {
			if mysqlReady(ctx, foreign, "orders") == nil {
				break
			}
			time.Sleep(time.Second)
		}
		if _, e := mysql(ctx, foreign, "orders", "CREATE TABLE stock(id INT PRIMARY KEY,quantity INT); INSERT INTO stock VALUES(1,10); INSERT INTO stock VALUES(2,90)", nil); e != nil {
			t.Fatal(e)
		}
		// SQL 관측은 원본에 남겨두고 실제 Binlog 다운로드만 다른 서버로 보낸다.
		realTool, e := exec.LookPath("mysqlbinlog")
		if e != nil {
			t.Fatal(e)
		}
		toolsDir := t.TempDir()
		wrapper := fmt.Sprintf("#!/bin/sh\ncase \"$*\" in *--read-from-remote-server*) exec %s \"$@\" --host=%s;; *) exec %s \"$@\";; esac\n", realTool, foreign, realTool)
		if e = os.WriteFile(filepath.Join(toolsDir, "mysqlbinlog"), []byte(wrapper), 0700); e != nil {
			t.Fatal(e)
		}
		t.Setenv("PATH", toolsDir+string(os.PathListSeparator)+os.Getenv("PATH"))
		mixed := req
		mixed.Backup.TaskID = 83
		mixed.Backup.ArtifactID = 83
		got, e := r.Collect(ctx, mixed)
		if e == nil || got.ArchiveID != "" {
			t.Fatalf("다른 서버 로그를 원본 자료로 게시: %+v %v", got, e)
		}
		if !strings.Contains(e.Error(), "GTID") {
			t.Fatalf("출처 검사 외 실패: %v", e)
		}
	})
	a, err := r.Collect(ctx, req)
	if err != nil {
		defaults, _ := remoteDefaults(req)
		defer os.Remove(defaults)
		diagnostic, e := exec.CommandContext(ctx, "mysqlbinlog", "--defaults-extra-file="+defaults, "--read-from-remote-server", "--raw", "--result-file="+dir+"/", req.Backup.Position.File).CombinedOutput()
		t.Fatalf("%v; 실제 수신 진단=%s (%v)", err, diagnostic, e)
	}
	if a.Confirmed.Position <= req.Backup.Position.Position {
		t.Fatal("완료 거래 A 미확정")
	}
	repeated, err := (Runner{BackupDirectory: dir}).Collect(ctx, req)
	if err != nil || repeated.ArchiveID != a.ArchiveID {
		t.Fatalf("재시작 중복 게시 %v", err)
	}
	if _, err = mysql(ctx, name, "orders", "FLUSH BINARY LOGS; INSERT INTO stock VALUES(3,30)", nil); err != nil {
		t.Fatal(err)
	}
	b, err := r.Collect(ctx, req)
	if err != nil {
		t.Fatal(err)
	}
	if b.Confirmed.File == a.Confirmed.File || len(b.Logs) < 2 {
		t.Fatal("회전 구간 연결 누락")
	}
	// 이미 보관한 이전 파일을 원본에서 만료시켜도 새 파일부터 이어 수집한다.
	if _, err = mysql(ctx, name, "orders", "PURGE BINARY LOGS TO '"+b.Confirmed.File+"'; INSERT INTO stock VALUES(4,40)", nil); err != nil {
		t.Fatal(err)
	}
	c, err := r.Collect(ctx, req)
	if err != nil || len(c.Logs) != len(b.Logs) {
		t.Fatalf("회전 후 재연결 실패 %v", err)
	}
	// 보관 이력이 없는 기준점의 원본 로그가 만료되면 구간을 새로 만들 수 없다.
	gapRequest := req
	gapRequest.Backup.TaskID = 82
	gap, e := r.Collect(ctx, gapRequest)
	if e == nil || gap.ArchiveID != "" {
		t.Fatal("만료된 미보관 로그 공백을 확정 구간으로 게시")
	}
	// 원본 종료 후 저장된 첫 확정점으로 복원한다.
	if _, err = docker(ctx, nil, "stop", name); err != nil {
		t.Fatal(err)
	}
	req.Action = "plan"
	req.ArchiveID = a.ArchiveID
	req.Purpose = "INSPECT"
	req.IncidentAt = a.ConfirmedAt
	plan, err := r.Execute(ctx, req)
	if err != nil {
		t.Fatal(err)
	}
	encoded, _ := json.Marshal(plan)
	json.Unmarshal(encoded, &req.Plan)
	wrongVersion := req
	wrongVersion.Action = "restore"
	wrongVersion.Backup.ServerVersion = "9.9.0"
	rejected, e := r.Execute(ctx, wrongVersion)
	if e != nil || rejected["invalidated"] != true {
		t.Fatal("아카이브 버전 변경을 검증 없이 복원")
	}
	for _, action := range []string{"restore", "replay", "verify"} {
		req.Action = action
		result, e := r.Execute(ctx, req)
		if e != nil || result["error"] != nil {
			if action == "replay" {
				raw, _ := json.Marshal(req.Plan["ranges"])
				var spans []LogRange
				json.Unmarshal(raw, &spans)
				for _, span := range spans {
					sql, _ := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--database=orders", fmt.Sprintf("--start-position=%d", span.Start), fmt.Sprintf("--stop-position=%d", span.End), filepath.Join(r.root(), a.ArchiveID, span.File)).Output()
					cmd := exec.CommandContext(ctx, "docker", "exec", "-i", candidateName, "mysql", "-uroot", "--binary-mode", "orders")
					cmd.Stdin = bytes.NewReader(sql)
					diagnostic, _ := cmd.CombinedOutput()
					t.Logf("테스트 재생 진단: %s", diagnostic)
				}
			}
			t.Fatalf("원본 중단 복구 %s: %v %v", action, result, e)
		}
	}
	restored, e := mysql(ctx, candidateName, "orders", "SELECT SUM(quantity) FROM stock", nil)
	if e != nil || strings.TrimSpace(string(restored)) != "30" {
		t.Fatalf("확정점 복구 합계 %s %v", restored, e)
	}
	if _, err = docker(ctx, nil, "start", name); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 60; i++ {
		if mysqlReady(ctx, name, "orders") == nil {
			break
		}
		time.Sleep(time.Second)
	}
	original, e := mysql(ctx, name, "orders", "SELECT SUM(quantity) FROM stock", nil)
	if e != nil || strings.TrimSpace(string(original)) != "100" {
		t.Fatalf("원본 변경 %s %v", original, e)
	}
	path := filepath.Join(r.root(), c.ArchiveID, c.Logs[0].Name)
	if err = os.WriteFile(path, []byte("broken"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = r.Collect(ctx, req); err == nil {
		t.Fatal("손상 구간을 사용 가능으로 게시")
	}
	req.Action = "plan"
	req.ArchiveID = c.ArchiveID
	req.IncidentAt = c.ConfirmedAt
	if _, err = r.Execute(ctx, req); err == nil {
		t.Fatal("손상 아카이브 복구 계획 허용")
	}
	t.Log("source=BOUND version=8.4 restart=IDEMPOTENT rotation=CONTINUOUS corruption=BLOCKED")
}
