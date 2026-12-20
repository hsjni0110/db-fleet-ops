package recovery

import (
	"context"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func isolatedCutoverCandidate(t *testing.T) (context.Context, string, string) {
	t.Helper()
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("실제 Docker 플랫폼 수용 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	t.Cleanup(cancel)
	id := fmt.Sprintf("%08x-1234-4234-8234-123456789abc", uint32(time.Now().UnixNano()))
	name := "fleetops-recovery-" + id
	runtime := &runtimeadapter.Docker{HostID: "pitr-profile-test"}
	t.Cleanup(func() {
		docker(context.Background(), nil, "rm", "-f", name)
		docker(context.Background(), nil, "volume", "rm", "fleetops-volume-"+id)
	})
	_, err := runtime.Ensure(ctx, port.InstanceSpec{
		HostID: runtime.HostID, InstanceID: id, VolumeID: id, CommandID: id,
		ImageDigest: runtimeadapter.ManagedImage, DatabaseName: "orders", NetworkMode: "none", CPU: "1", MemoryBytes: 1 << 30,
	})
	if err != nil {
		t.Fatal(err)
	}
	for mysqlReady(ctx, name, "orders") != nil {
		select {
		case <-ctx.Done():
			t.Fatal("격리 복구본 시작 시간 초과")
		case <-time.After(time.Second):
		}
	}
	return ctx, name, id
}

func TestRecovery84StartsWithDurableGTIDWhileIsolated(t *testing.T) {
	ctx, name, _ := isolatedCutoverCandidate(t)
	settings, err := mysql(ctx, name, "orders", "SELECT @@log_bin,@@gtid_mode,@@enforce_gtid_consistency,@@sync_binlog,@@innodb_flush_log_at_trx_commit", nil)
	if err != nil || strings.TrimSpace(string(settings)) != "1\tON\tON\t1\t1" {
		t.Fatalf("복구본 전환 후 백업·복제를 이어갈 수 없는 프로필: %q %v", settings, err)
	}
	network, err := docker(ctx, nil, "inspect", "--format", "{{.HostConfig.NetworkMode}}", name)
	if err != nil || strings.TrimSpace(string(network)) != "none" {
		t.Fatalf("승인 전 복구본의 네트워크 격리 해제: %q %v", network, err)
	}
}

func TestPreparedPitrCandidateAllowsManagedTCPControl(t *testing.T) {
	ctx, name, _ := isolatedCutoverCandidate(t)
	if _, err := mysql(ctx, name, "orders", "SET GLOBAL super_read_only=ON", nil); err != nil {
		t.Fatal(err)
	}
	if err := PrepareCutoverCredentials(ctx, name, "orders", "pitr-internal-test-password"); err != nil {
		t.Fatal(err)
	}
	cmd := exec.CommandContext(ctx, "docker", "exec", name, "sh", "-c", `export MYSQL_PWD="$(cat /run/fleetops-root)"; exec mysql --protocol=TCP -h127.0.0.1 -uroot --batch --skip-column-names -e 'SET PERSIST super_read_only=OFF; SET PERSIST read_only=OFF; SELECT @@super_read_only,@@read_only'`)
	output, err := cmd.CombinedOutput()
	if err != nil || strings.TrimSpace(string(output)) != "0\t0" {
		t.Fatalf("인증 준비 후 기존 관리 경로 접근 실패: %s %v", output, err)
	}
}

func TestCutoverVerificationRejectsUnapprovedScope(t *testing.T) {
	ctx, name, id := isolatedCutoverCandidate(t)
	if _, err := mysql(ctx, name, "orders", "CREATE TABLE stock(id INT PRIMARY KEY); INSERT INTO stock VALUES(1); SET GLOBAL super_read_only=ON", nil); err != nil {
		t.Fatal(err)
	}
	request := Request{CandidateID: id, Schema: "orders", Plan: map[string]any{"expectations": map[string]string{"technical": "통과", "rows:stock": "1"}}, Backup: Backup{Tables: map[string]int64{"stock": 1}}}
	approved, err := verify(ctx, name, request)
	if err != nil {
		t.Fatal(err)
	}
	fingerprint := approved["fingerprint"].(string)
	if _, err := VerifyCutoverCandidate(ctx, name, request, fingerprint); err != nil {
		t.Fatalf("동일한 승인 복구본 거부: %v", err)
	}
	if _, err := VerifyCutoverCandidate(ctx, name, request, "different-version"); err == nil {
		t.Fatal("다른 승인 버전 허용")
	}
	if _, err := mysql(ctx, name, "orders", "SET GLOBAL super_read_only=OFF; SET GLOBAL read_only=OFF; CREATE TABLE unapproved(id INT); SET GLOBAL super_read_only=ON", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := VerifyCutoverCandidate(ctx, name, request, fingerprint); err == nil {
		t.Fatal("승인에 포함되지 않은 테이블 허용")
	}
}
