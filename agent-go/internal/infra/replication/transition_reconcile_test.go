package replication

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/infra/routing"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestPitrRejectsNewSourceWritesOutsideApprovedBoundary(t *testing.T) {
	db, source, _ := sourceFixture(t)
	// 이전 Primary들의 UUID가 함께 남는 실제 재전환 이력을 재현한다.
	if err := rootSQL(context.Background(), source.RuntimeID, strings.NewReader("SET GTID_NEXT='aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa:1'; BEGIN; COMMIT; SET GTID_NEXT='AUTOMATIC';")); err != nil {
		t.Fatal(err)
	}
	rows, err := accountRows(context.Background(), source.RuntimeID, "SHOW BINARY LOG STATUS;")
	if err != nil || len(rows) < 1 {
		t.Fatal(err)
	}
	fields := strings.Split(rows[0], "\t")
	var position int
	if err = db.QueryRow("SELECT CAST(? AS UNSIGNED)", fields[1]).Scan(&position); err != nil {
		t.Fatal(err)
	}
	r := transitionRequest{Source: source, Recovery: &recoveryApproval{Request: recovery.Request{Plan: map[string]any{"sourceBoundary": recovery.Position{File: fields[0], Position: position}}}}}
	if err = requireApprovedBoundary(context.Background(), r); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec("INSERT INTO orders.pause_probe VALUES(100)"); err != nil {
		t.Fatal(err)
	}
	if err = requireApprovedBoundary(context.Background(), r); err == nil {
		t.Fatal("승인 이후 원본 쓰기를 제외 범위에 자동 포함함")
	}
}

func TestReconcileReadsActualFenceRouteAndCommitWithoutNewWrites(t *testing.T) {
	_, source, _ := sourceFixture(t)
	db, target, _ := sourceFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	network := os.Getenv("FOUNDATION_NETWORK")
	router := &routing.HAProxy{HostID: source.HostID, Network: network, StateDirectory: t.TempDir()}
	proxy, err := router.Ensure(ctx, source.InstanceID, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { exec.Command("docker", "rm", "-f", "fleetops-proxy-"+source.InstanceID).Run() })
	on := true
	if err = router.Apply(ctx, port.RoutingDecision{ClusterID: source.InstanceID, TopologyVersion: 2, InstanceID: target.InstanceID, SourceInstanceID: target.InstanceID, ProxyRuntimeID: proxy.RuntimeID, Mode: "maint", PrimaryReady: &on}); err != nil {
		t.Fatal(err)
	}
	// Agent가 재시작해도 이전 Primary를 가리키는 관측 명령이 새 접속 경로를 덮어쓰면 안 된다.
	restartedRouter := &routing.HAProxy{HostID: source.HostID, Network: network, StateDirectory: router.StateDirectory}
	if err = restartedRouter.Apply(ctx, port.RoutingDecision{ClusterID: source.InstanceID, TopologyVersion: 1, InstanceID: source.InstanceID, SourceInstanceID: source.InstanceID, ProxyRuntimeID: proxy.RuntimeID, Mode: "maint", PrimaryReady: &on}); err == nil {
		t.Fatal("재시작 후 이전 토폴로지의 라우팅 명령 허용")
	}
	sourceState, err := transitionState(ctx, source.RuntimeID)
	if err != nil {
		t.Fatal(err)
	}
	targetState, err := transitionState(ctx, target.RuntimeID)
	if err != nil {
		t.Fatal(err)
	}
	r := transitionRequest{TransitionID: target.InstanceID, ClusterID: source.InstanceID, Intent: "PLANNED_SWITCHOVER", Source: source, Target: target, SourceUUID: sourceState.UUID, TargetUUID: targetState.UUID, DatabaseName: "orders", ServiceUsername: "orders_app", ServicePassword: "replica-service-test"}
	if err = prepareServiceAccount(ctx, r); err != nil {
		t.Fatal(err)
	}
	for verifyServiceCommit(ctx, r) != nil {
		select {
		case <-ctx.Done():
			t.Fatal("서비스 접속 준비 실패")
		case <-time.After(200 * time.Millisecond):
		}
	}
	h := TransitionHandler{Runtime: &runtimeadapter.Docker{HostID: source.HostID, ManagedNetwork: network}, HostID: source.HostID, Directory: t.TempDir()}
	if err = h.fence(ctx, source); err != nil {
		t.Fatal(err)
	}
	saved := TransitionResult{TransitionID: r.TransitionID, SourceUUID: r.SourceUUID, TargetUUID: r.TargetUUID, Fenced: true, WholeSeedVerified: true, FinalGTIDIncluded: true, ErrantFree: true, Stages: map[string]time.Time{"WRITE_PAUSE_STARTED": time.Now().Add(-time.Second)}}
	if err = h.record(&saved, "SERVICE_COMMITTED"); err != nil {
		t.Fatal(err)
	}
	payload, _ := json.Marshal(r)
	task := port.Task{TaskType: "MYSQL_TRANSITION", ParametersJSON: string(payload)}
	var before, after string
	if err = db.QueryRow("SELECT @@GLOBAL.gtid_executed").Scan(&before); err != nil {
		t.Fatal(err)
	}
	result, ok := h.Reconcile(ctx, task)
	var actual TransitionResult
	if !ok || json.Unmarshal([]byte(result), &actual) != nil || !actual.ServiceRestored || !actual.Verified {
		t.Fatalf("완료 근거와 실제 상태 재대조 실패: %s", result)
	}
	if err = db.QueryRow("SELECT @@GLOBAL.gtid_executed").Scan(&after); err != nil || before != after {
		t.Fatalf("대조 중 새 트랜잭션 실행: %s %s %v", before, after, err)
	}
	delete(saved.Stages, "SERVICE_COMMITTED")
	if err = h.record(&saved, "TARGET_PROMOTED"); err != nil {
		t.Fatal(err)
	}
	result, ok = h.Reconcile(ctx, task)
	if !ok || json.Unmarshal([]byte(result), &actual) != nil || actual.ServiceRestored || actual.Verified {
		t.Fatalf("완료 근거 없는 승격을 성공으로 처리: %s", result)
	}
}
