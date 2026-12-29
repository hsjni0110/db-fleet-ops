package sqleditor

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// 서비스 계정이 없는 Replica를 따로 만들고 계정 SQL과 업무 SQL의 복제 경계를 검증한다.
func TestIsolatedAccountGrantsDoNotStopReplica(t *testing.T) {
	if os.Getenv("SQL_EDITOR_DOCKER") != "true" {
		t.Skip("격리 Docker 복제 검증 전용")
	}
	dir := os.Getenv("SQL_EDITOR_HELPER_DIRECTORY")
	if dir == "" {
		t.Fatal("정적 helper 경로 필요")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	suffix := fmt.Sprintf("%d", time.Now().UnixNano())
	network := "sql-replica-test-" + suffix
	call := func(args ...string) string {
		t.Helper()
		b, e := exec.CommandContext(ctx, "docker", args...).CombinedOutput()
		if e != nil {
			t.Fatalf("fixture docker %s 실패: %v %s", args[0], e, b)
		}
		return strings.TrimSpace(string(b))
	}
	call("network", "create", network)
	t.Cleanup(func() { exec.Command("docker", "network", "rm", network).Run() })
	instanceID := fmt.Sprintf("%08x-0010-4000-8000-123456789abc", uint32(time.Now().UnixNano()))
	create := func(name, serverID string) string {
		id := call("run", "-d", "--name", name, "--network", network, "--label", "db-fleetops.host-id=sql-replica-test", "--label", "db-fleetops.instance-id="+instanceID, "--label", "db-fleetops.command-id=fixture", "-e", "MYSQL_ROOT_PASSWORD=fixture-only-password", "--tmpfs", "/var/lib/mysql", "--tmpfs", "/run", "mysql:8.4.13", "--server-id="+serverID, "--gtid-mode=ON", "--enforce-gtid-consistency=ON", "--log-bin=mysql-bin")
		t.Cleanup(func() { exec.Command("docker", "rm", "-f", id).Run() })
		return id
	}
	sourceName := "sql-primary-test-" + suffix
	source := create(sourceName, "101")
	replica := create("sql-replica-test-"+suffix, "102")
	root := func(id, query string) (string, error) {
		cmd := exec.CommandContext(ctx, "docker", "exec", "-i", id, "sh", "-c", `MYSQL_PWD=fixture-only-password exec mysql -uroot --protocol=TCP -h127.0.0.1 --batch --skip-column-names`)
		cmd.Stdin = strings.NewReader(query)
		b, e := cmd.Output()
		return strings.TrimSpace(string(b)), e
	}
	mustRoot := func(id, query string) string {
		t.Helper()
		value, e := root(id, query)
		if e != nil {
			t.Fatal("격리 root SQL 실패", e)
		}
		return value
	}
	for _, id := range []string{source, replica} {
		ready := false
		for i := 0; i < 80; i++ {
			if _, e := root(id, "SELECT 1"); e == nil {
				ready = true
				break
			}
			time.Sleep(500 * time.Millisecond)
		}
		if !ready {
			t.Fatal("fixture not ready")
		}
	}
	call("exec", source, "sh", "-c", "printf %s fixture-only-password > /run/fleetops-root; chmod 600 /run/fleetops-root")
	// 이미지 초기화 GTID를 양쪽에서 제거하여 복제 경계를 업무 스키마 생성부터 시작한다.
	mustRoot(source, "RESET BINARY LOGS AND GTIDS; CREATE DATABASE orders; CREATE TABLE orders.events(id BIGINT PRIMARY KEY); SET SESSION sql_log_bin=0; CREATE USER 'orders_app'@'%' IDENTIFIED BY 'fixture-service-password'; GRANT SELECT,INSERT,UPDATE,DELETE ON orders.* TO 'orders_app'@'%'; CREATE USER 'fixture_repl'@'%' IDENTIFIED BY 'fixture-replication-password'; GRANT REPLICATION SLAVE ON *.* TO 'fixture_repl'@'%';")
	mustRoot(replica, "RESET BINARY LOGS AND GTIDS; CHANGE REPLICATION SOURCE TO SOURCE_HOST='"+sourceName+"',SOURCE_USER='fixture_repl',SOURCE_PASSWORD='fixture-replication-password',SOURCE_AUTO_POSITION=1,GET_SOURCE_PUBLIC_KEY=1; START REPLICA;")
	waitReplica := func() {
		t.Helper()
		gtid := mustRoot(source, "SELECT @@GLOBAL.gtid_executed")
		if result := mustRoot(replica, "SELECT WAIT_FOR_EXECUTED_GTID_SET('"+gtid+"',10)"); result != "0" {
			t.Fatalf("복제 대기 실패: %s", result)
		}
	}
	waitReplica()
	if count := mustRoot(replica, "SELECT COUNT(*) FROM mysql.user WHERE user='orders_app'"); count != "0" {
		t.Fatal("Replica에 서비스 계정이 이미 존재")
	}
	uuid := mustRoot(source, "SELECT @@server_uuid")
	d := Docker{HostID: "sql-replica-test", HelperDirectory: dir}
	c := Command{ID: instanceID, HostID: d.HostID, InstanceID: instanceID, RuntimeID: source, ServerUUID: uuid, DatabaseName: "orders", ServiceUsername: "orders_app"}
	execute := func(query string) Report {
		t.Helper()
		c.SQL = query
		c.Deadline = time.Now().Add(45 * time.Second)
		r := d.Execute(ctx, c)
		if r.State != "SUCCEEDED" || !r.RuntimeStopped {
			t.Fatalf("helper SQL 실패: state=%s code=%s", r.State, r.Result.ErrorCode)
		}
		return r
	}
	before := mustRoot(source, "SELECT @@GLOBAL.gtid_executed")
	r := execute("GRANT TRIGGER ON orders.events TO 'orders_app'@'%'")
	if !r.Result.HACompatible || len(r.Result.ServiceGrants) != 3 {
		t.Fatalf("로컬 GRANT snapshot: %+v", r.Result)
	}
	execute("REVOKE TRIGGER ON orders.events FROM 'orders_app'@'%'")
	execute("CREATE USER 'editor_local'@'%' IDENTIFIED BY 'fixture-local-password'")
	execute("ALTER USER 'editor_local'@'%' IDENTIFIED BY 'fixture-updated-password'")
	execute("RENAME USER 'editor_local'@'%' TO 'editor_local_renamed'@'%'")
	execute("DROP USER 'editor_local_renamed'@'%'")
	after := mustRoot(source, "SELECT @@GLOBAL.gtid_executed")
	if before != after {
		t.Fatalf("계정 SQL이 업무 GTID를 변경: %s -> %s", before, after)
	}
	// 바로 다음 새 연결의 업무 DDL과 DML이 실제로 전파되어야 한다.
	execute("CREATE TABLE orders.after_grant(id INT PRIMARY KEY)")
	execute("INSERT INTO orders.after_grant VALUES (7)")
	waitReplica()
	if value := mustRoot(replica, "SELECT id FROM orders.after_grant"); value != "7" {
		t.Fatal("업무 DDL/DML 복제 누락")
	}
	if count := mustRoot(replica, "SELECT COUNT(*) FROM mysql.user WHERE user IN ('orders_app','editor_local','editor_local_renamed')"); count != "0" {
		t.Fatal("호스트 로컬 계정이 Replica로 전파됨")
	}
	status := mustRoot(replica, "SELECT SERVICE_STATE FROM performance_schema.replication_applier_status")
	if status != "ON" {
		t.Fatalf("Replica applier 중지: %s", status)
	}
	if errors := mustRoot(replica, "SELECT COUNT(*) FROM performance_schema.replication_applier_status_by_worker WHERE LAST_ERROR_NUMBER <> 0"); errors != "0" {
		t.Fatal("Replica applier 오류")
	}
}
