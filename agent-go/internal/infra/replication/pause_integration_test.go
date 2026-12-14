package replication

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"

	"db-fleetops-agent/internal/application"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	driver "github.com/go-sql-driver/mysql"
)

func sourceFixture(t *testing.T) (*sql.DB, port.InstanceRef, string) {
	t.Helper()
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("실제 MySQL 플랫폼 수용 테스트 전용")
	}
	id := fmt.Sprintf("%08x-0005-4000-8000-123456789abc", uint32(time.Now().UnixNano()))
	network := os.Getenv("FOUNDATION_NETWORK")
	runtime := &runtimeadapter.Docker{HostID: "replica-test", ManagedNetwork: network}
	t.Cleanup(func() {
		exec.Command("docker", "rm", "-f", "fleetops-db-"+id).Run()
		exec.Command("docker", "volume", "rm", "fleetops-volume-"+id).Run()
	})
	r := agentmysql.ProvisionRequest{InstanceID: id, VolumeID: id, HostID: runtime.HostID, CommandID: "source-test", ProfileID: "mysql-8.4.13", DatabaseName: "orders", Username: "fleetops_admin", Password: "replica-internal-test-password-longer-than-32", ServiceUsername: "orders_app", ServicePassword: "replica-service-test"}
	raw, _ := json.Marshal(r)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	payload, err := (&agentmysql.Bootstrap{Runtime: runtime, HostID: runtime.HostID, Network: network}).Handle(ctx, port.Task{TaskType: "MYSQL_INSTANCE_PROVISION", ParametersJSON: string(raw)})
	var result struct {
		Verified  bool
		RuntimeID string
	}
	if err != nil || json.Unmarshal([]byte(payload), &result) != nil || !result.Verified {
		t.Fatalf("원본 생성 실패: %v %s", err, payload)
	}
	cfg := driver.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr = r.Username, r.Password, "tcp", "fleetops-db-"+id+":3306"
	cfg.Timeout = 3 * time.Second
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if _, err = db.Exec("CREATE TABLE orders.pause_probe(id INT PRIMARY KEY)"); err != nil {
		t.Fatal(err)
	}
	return db, port.InstanceRef{HostID: runtime.HostID, InstanceID: id, VolumeID: id, CommandID: r.CommandID, RuntimeID: result.RuntimeID}, r.Password
}

func TestWritePauseBlocksWritesAndReleases(t *testing.T) {
	db, _, _ := sourceFixture(t)
	err := WithWritePause(context.Background(), db, func(ctx context.Context) error {
		deadline, cancel := context.WithTimeout(ctx, 500*time.Millisecond)
		defer cancel()
		if _, err := db.ExecContext(deadline, "INSERT INTO orders.pause_probe VALUES(1)"); err == nil {
			t.Fatal("seed 검증 중 원본 쓰기가 허용됨")
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if _, err = db.ExecContext(ctx, "INSERT INTO orders.pause_probe VALUES(2)"); err != nil {
		t.Fatalf("잠금 해제 후 쓰기 실패: %v", err)
	}
}

func TestWritePauseDeadlineAbortsAndReleases(t *testing.T) {
	db, _, _ := sourceFixture(t)
	started := time.Now()
	err := WithWritePause(context.Background(), db, func(ctx context.Context) error {
		<-ctx.Done()
		return nil
	})
	if err == nil {
		t.Fatal("제한 시간 초과를 성공 처리함")
	}
	if elapsed := time.Since(started); elapsed > MaximumWritePause {
		t.Fatalf("최대 쓰기 중지 시간 초과: %s", elapsed)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if _, err = db.ExecContext(ctx, "INSERT INTO orders.pause_probe VALUES(3)"); err != nil {
		t.Fatalf("시간 초과 후 원본 쓰기 차단 잔존: %v", err)
	}
	t.Logf("시간 초과 생성 중단·원본 쓰기 재개: %s", time.Since(started))
}

func TestWholeInstanceSeedRestoresAllSchemas(t *testing.T) {
	db, source, password := sourceFixture(t)
	if _, err := db.Exec("CREATE DATABASE payments"); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("CREATE TABLE payments.receipts(id INT PRIMARY KEY, amount INT)"); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("INSERT INTO payments.receipts VALUES(1,700)"); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("INSERT INTO orders.pause_probe VALUES(100)"); err != nil {
		t.Fatal(err)
	}
	var sourceUUID string
	if err := db.QueryRow("SELECT @@server_uuid").Scan(&sourceUUID); err != nil {
		t.Fatal(err)
	}
	id := fmt.Sprintf("%08x-0005-4000-8000-123456789abc", uint32(time.Now().UnixNano()))
	t.Cleanup(func() {
		exec.Command("docker", "rm", "-f", "fleetops-db-"+id).Run()
		exec.Command("docker", "volume", "rm", "fleetops-volume-"+id).Run()
	})
	runtime := &runtimeadapter.Docker{HostID: source.HostID, ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}
	builder := SeedBuilder{Runtime: runtime, HostID: source.HostID, Network: runtime.ManagedNetwork, Directory: t.TempDir()}
	request := CreateReplica{Source: source, SourceUUID: sourceUUID, InstanceID: id, ServerID: 22, CommandID: "seed-test", Username: "fleetops_admin", Password: password, ServiceUsername: "orders_reader", ServicePassword: "read-only-test-password"}
	raw, _ := json.Marshal(request)
	dispatcher := &countingReplicaDispatcher{handler: &Handler{Builder: builder}}
	journal := t.TempDir()
	executor := &application.ManagedOperationExecutor{Directory: journal, Next: dispatcher, Runtime: runtime, HostID: source.HostID}
	command := port.Task{TaskID: 5, ExecutionAttempt: 1, TaskType: "MYSQL_REPLICA_CREATE", ParametersJSON: string(raw)}
	payload, err := executor.Dispatch(context.Background(), command)
	var result SeedResult
	if json.Unmarshal([]byte(payload), &result) != nil {
		t.Fatalf("생성 결과 형식 오류: %s", payload)
	}
	if err != nil {
		t.Fatal(err)
	}
	if !result.Verified || result.ServerUUID == "" || result.ServerUUID == sourceUUID {
		t.Fatalf("전체 seed 검증 미완료: %+v", result)
	}
	if err = result.Manifest.Validate(sourceUUID, []string{"orders", "payments"}); err != nil {
		t.Fatal(err)
	}
	cfg := driver.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr = "orders_reader", "read-only-test-password", "tcp", "fleetops-db-"+id+":3306"
	replica, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer replica.Close()
	var value int
	if err = replica.QueryRow("SELECT amount FROM payments.receipts WHERE id=1").Scan(&value); err != nil || value != 700 {
		t.Fatalf("전체 스키마 복원 누락: %d %v", value, err)
	}
	if _, err = replica.Exec("INSERT INTO payments.receipts VALUES(2,900)"); err == nil {
		t.Fatal("읽기 계정 쓰기 허용")
	}
	restarted := &application.ManagedOperationExecutor{Directory: journal, Next: dispatcher, Runtime: runtime, HostID: source.HostID}
	replayed, err := restarted.Dispatch(context.Background(), command)
	if err != nil || replayed != payload || dispatcher.executions != 1 {
		t.Fatalf("응답 유실 후 Replica 부작용 재실행: executions=%d err=%v", dispatcher.executions, err)
	}
	t.Log("replica-create-executions=1 result-replayed=true")
	if _, err = db.Exec("INSERT INTO payments.receipts VALUES(2,900)"); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(8 * time.Second)
	replicated := false
	for time.Now().Before(deadline) {
		if replica.QueryRow("SELECT amount FROM payments.receipts WHERE id=2").Scan(&value) == nil && value == 900 {
			replicated = true
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if !replicated {
		t.Fatal("seed 이후 쓰기가 GTID 복제로 전달되지 않음")
	}
	t.Logf("전체 seed 검증: schemas=%v source=%s replica=%s", result.Manifest.Schemas, sourceUUID, result.ServerUUID)
}

func TestAbandonedPauseSessionExpiresOnServer(t *testing.T) {
	db, _, _ := sourceFixture(t)
	started := time.Now()
	err := WithWritePause(context.Background(), db, func(ctx context.Context) error {
		// Agent의 정상 해제 코드가 실행되지 않는 동안에도 서버가 잠금을 만료시키는지 확인한다.
		time.Sleep(25 * time.Second)
		write, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if _, err := db.ExecContext(write, "INSERT INTO orders.pause_probe VALUES(5)"); err != nil {
			t.Fatalf("서버 측 만료 후 쓰기 차단 잔존: %v", err)
		}
		return nil
	})
	if err == nil {
		t.Fatal("만료된 잠금으로 seed 성공 처리")
	}
	if time.Since(started) > MaximumWritePause {
		t.Fatal("서버 측 잠금 만료가 최대 중지 시간을 초과")
	}
	t.Log("정상 UNLOCK 미실행 상태에서도 서버 측 만료로 쓰기 재개")
}

// 실행 결과를 받지 못한 후 새 실행기가 같은 원장을 읽는 상황을 재현한다.
type countingReplicaDispatcher struct {
	handler    *Handler
	executions int
}

func (d *countingReplicaDispatcher) Dispatch(ctx context.Context, task port.Task) (string, error) {
	d.executions++
	return d.handler.Handle(ctx, task)
}

func TestHiddenSourceEventIsRejectedBeforeAllocation(t *testing.T) {
	_, source, password := sourceFixture(t)
	if err := rootSQL(context.Background(), source.RuntimeID, strings.NewReader("CREATE DATABASE payments; CREATE EVENT payments.future_event ON SCHEDULE AT CURRENT_TIMESTAMP + INTERVAL 1 DAY DO SELECT 1;")); err != nil {
		t.Fatal(err)
	}
	runtime := &allocationCounter{InstanceRuntime: &runtimeadapter.Docker{HostID: source.HostID, ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}}
	builder := SeedBuilder{Runtime: runtime, HostID: source.HostID, Network: os.Getenv("FOUNDATION_NETWORK"), Directory: t.TempDir()}
	db, err := openDatabase("fleetops-db-"+source.InstanceID, "fleetops_admin", password)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var uuid string
	if err = db.QueryRow("SELECT @@server_uuid").Scan(&uuid); err != nil {
		t.Fatal(err)
	}
	_, err = builder.Build(context.Background(), CreateReplica{Source: source, SourceUUID: uuid, InstanceID: "aabbccdd-0005-4000-8000-123456789abc", ServerID: 22, CommandID: "test", Username: "fleetops_admin", Password: password, ServiceUsername: "orders_reader", ServicePassword: "read-test-password"})
	if err == nil || runtime.allocations != 0 {
		t.Fatalf("누락될 원본 Event를 자원 생성 전에 거부하지 않음: allocations=%d err=%v", runtime.allocations, err)
	}
}

type allocationCounter struct {
	port.InstanceRuntime
	allocations int
}

func (r *allocationCounter) Ensure(context.Context, port.InstanceSpec) (port.RuntimeInstance, error) {
	r.allocations++
	return port.RuntimeInstance{}, fmt.Errorf("검증 전 할당 감지")
}
