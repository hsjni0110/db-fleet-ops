package replication

import (
	"context"
	"db-fleetops-agent/internal/infra/routing"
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

// 매번 격리된 fixture를 만들고 삭제한다. 운영 클러스터나 원본 재시작은 사용하지 않는다.
func TestStoppedPrimaryBestEffortPromotesAndReconciles(t *testing.T) {
	db, source, password := sourceFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	var sourceUUID string
	if err := db.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&sourceUUID); err != nil {
		t.Fatal(err)
	}
	id := fmt.Sprintf("%08x-0006-4000-8000-123456789abc", uint32(time.Now().UnixNano()))
	t.Cleanup(func() {
		exec.Command("docker", "rm", "-f", "fleetops-db-"+id).Run()
		exec.Command("docker", "volume", "rm", "fleetops-volume-"+id).Run()
	})
	runtime := &runtimeadapter.Docker{HostID: source.HostID, ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}
	directory := t.TempDir()
	builder := SeedBuilder{Runtime: runtime, HostID: source.HostID, Network: runtime.ManagedNetwork, Directory: directory}
	createRequest := CreateReplica{Source: source, SourceUUID: sourceUUID, InstanceID: id, ServerID: 31, CommandID: "best-effort-seed", Username: "fleetops_admin", Password: password, ServiceUsername: "orders_reader", ServicePassword: "read-only-test-password"}
	seed, err := builder.Build(ctx, createRequest)
	if err != nil || !seed.Verified {
		t.Fatalf("seed: %v %+v", err, seed)
	}
	if err = StartReplication(ctx, createRequest, seed); err != nil {
		t.Fatal(err)
	}
	target := port.InstanceRef{HostID: source.HostID, InstanceID: id, RuntimeID: seed.RuntimeID, VolumeID: id, CommandID: "best-effort-seed"}
	router := &routing.HAProxy{HostID: source.HostID, Network: runtime.ManagedNetwork, StateDirectory: t.TempDir()}
	proxy, err := router.Ensure(ctx, source.InstanceID, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { exec.Command("docker", "rm", "-f", "fleetops-proxy-"+source.InstanceID).Run() })
	if _, err = db.ExecContext(ctx, "INSERT INTO orders.pause_probe VALUES(501)"); err != nil {
		t.Fatal(err)
	}
	var final string
	if err = db.QueryRowContext(ctx, "SELECT @@GLOBAL.gtid_executed").Scan(&final); err != nil {
		t.Fatal(err)
	}
	replica, err := openDatabase("fleetops-db-"+id, "fleetops_admin", password)
	if err != nil {
		t.Fatal(err)
	}
	defer replica.Close()
	if err = waitForReceivedGTIDs(ctx, replica, final); err != nil {
		t.Fatal("catchup", err)
	}
	if err = runtime.Stop(ctx, source); err != nil {
		t.Fatal(err)
	}
	r := transitionRequest{TransitionID: id, Intent: "HA_FAILOVER", ClusterID: source.InstanceID, SourceUUID: sourceUUID, TargetUUID: seed.ServerUUID, Source: source, Target: target, ProxyRuntimeID: proxy.RuntimeID, DatabaseName: "orders", Username: "fleetops_admin", Password: password, ServiceUsername: "orders_app", ReadUsername: "orders_reader", ServicePassword: "replica-service-test", Candidates: []transitionCandidate{{Reference: target, ServerUUID: seed.ServerUUID}}}
	h := TransitionHandler{Runtime: runtime, Router: router, HostID: source.HostID, Directory: directory, Authorize: func(context.Context, port.Task) error { return nil }}
	invoke := func() (TransitionResult, port.Task) {
		raw, _ := json.Marshal(r)
		task := port.Task{TaskType: "MYSQL_TRANSITION", ParametersJSON: string(raw)}
		payload, err := h.Handle(ctx, task)
		var result TransitionResult
		if err != nil || json.Unmarshal([]byte(payload), &result) != nil {
			t.Fatal(err, payload)
		}
		return result, task
	}
	result, _ := invoke()
	if result.MutationStarted || result.ServiceRestored {
		t.Fatalf("LOSSLESS allowed stopped source: %+v", result)
	}
	r.Strategy = "BEST_EFFORT"
	r.DataLossAccepted = true
	// 확인할 수 없는 peer와 멈춘 applier는 변경을 시작하기 전에 차단한다.
	missing := transitionCandidate{Reference: port.InstanceRef{HostID: source.HostID, InstanceID: "missing-peer", RuntimeID: "missing-runtime", VolumeID: "missing-volume", CommandID: "missing-command"}, ServerUUID: "dddddddd-dddd-dddd-dddd-dddddddddddd"}
	r.Candidates = append(r.Candidates, missing)
	blocked, _ := invoke()
	if blocked.MutationStarted || blocked.ServiceRestored {
		t.Fatalf("missing peer allowed: %+v", blocked)
	}
	r.Candidates = r.Candidates[:1]
	if err = rootSQL(ctx, target.RuntimeID, strings.NewReader("STOP REPLICA SQL_THREAD;")); err != nil {
		t.Fatal(err)
	}
	blocked, _ = invoke()
	if blocked.MutationStarted || blocked.ServiceRestored {
		t.Fatalf("stopped applier allowed: %+v", blocked)
	}
	if err = rootSQL(ctx, target.RuntimeID, strings.NewReader("START REPLICA SQL_THREAD;")); err != nil {
		t.Fatal(err)
	}
	result, task := invoke()
	if !result.ServiceRestored || !result.Fenced || !transitionDataProof(r, result) || result.FinalGTID != "" {
		t.Fatalf("BEST_EFFORT failed: %+v", result)
	}
	if err = h.inspectFence(ctx, source); err != nil {
		t.Fatal(err)
	}
	var before, after string
	replica.QueryRowContext(ctx, "SELECT @@GLOBAL.gtid_executed").Scan(&before)
	payload, ok := h.Reconcile(ctx, task)
	var reconciled TransitionResult
	if !ok || json.Unmarshal([]byte(payload), &reconciled) != nil || !reconciled.Verified || !reconciled.ServiceRestored {
		t.Fatalf("reconcile: %s", payload)
	}
	replica.QueryRowContext(ctx, "SELECT @@GLOBAL.gtid_executed").Scan(&after)
	if before != after {
		t.Fatal("reconcile wrote transactions")
	}
	if !strings.Contains(result.Reason, "검증 완료") {
		t.Fatal(result.Reason)
	}
}

func TestBestEffortGTIDProofRejectsKnownErrantUUID(t *testing.T) {
	db, _, _ := sourceFixture(t)
	source := "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
	target := "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
	ancestor := "cccccccc-cccc-cccc-cccc-cccccccccccc"
	r := transitionRequest{SourceUUID: source, Candidates: []transitionCandidate{{ServerUUID: target}}}
	manifest := SeedManifest{ExecutedGTID: ancestor + ":1-4," + source + ":1-5," + target + ":1-2"}
	for _, tc := range []struct {
		set   string
		valid bool
	}{
		{source + ":1-9", true}, {source + ":1-9:12:20-30", true}, {source + ":Tag:1", false}, {ancestor + ":1-4," + source + ":1-9", true},
		{target + ":1-2", true}, {target + ":1-3", false}, {ancestor + ":1-5", false}, {"invalid-gtid", false},
	} {
		err := verifyKnownGTIDs(context.Background(), db, r, manifest, tc.set)
		if (err == nil) != tc.valid {
			t.Errorf("%s: %v", tc.set, err)
		}
	}
	taggedSeed := manifest
	taggedSeed.ExecutedGTID += "," + source + ":Tag:1"
	if verifyKnownGTIDs(context.Background(), db, r, taggedSeed, taggedSeed.ExecutedGTID) == nil {
		t.Fatal("seed 차집합에 가려진 tagged GTID 허용")
	}

}

func TestBestEffortFenceRequiresStoppedSourceAndRestartDisabled(t *testing.T) {
	_, source, _ := sourceFixture(t)
	ctx := context.Background()
	runtime := &runtimeadapter.Docker{HostID: source.HostID, ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}
	h := TransitionHandler{Runtime: runtime, HostID: source.HostID}
	if h.fenceStoppedSource(ctx, source) == nil {
		t.Fatal("실행 중 원본을 종료 전용 경로에서 차단함")
	}
	actual, err := runtime.Inspect(ctx, source)
	if err != nil || actual.State != "running" {
		t.Fatal("차단 거절 후 원본 실행 상태 변경")
	}
	if err = runtime.Stop(ctx, source); err != nil {
		t.Fatal(err)
	}
	if err = exec.Command("docker", "update", "--restart=always", source.RuntimeID).Run(); err != nil {
		t.Fatal(err)
	}
	if h.inspectFence(ctx, source) == nil {
		t.Fatal("재시작 가능한 원본을 fenced로 인정함")
	}
	if err = h.fenceStoppedSource(ctx, source); err != nil {
		t.Fatal(err)
	}
	if err = h.inspectFence(ctx, source); err != nil {
		t.Fatal(err)
	}
}
