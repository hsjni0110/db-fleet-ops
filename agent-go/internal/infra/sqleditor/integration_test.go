package sqleditor

import (
	"context"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// 이 검증은 이름이 고유한 임시 컨테이너만 변경하며 사용자 인스턴스에는 접속하지 않는다.
func TestIsolatedMySQLExecutor(t *testing.T) {
	if os.Getenv("SQL_EDITOR_DOCKER") != "true" {
		t.Skip("격리 Docker 검증 전용")
	}
	dir := os.Getenv("SQL_EDITOR_HELPER_DIRECTORY")
	if dir == "" {
		t.Fatal("정적 helper 경로 필요")
	}
	id := fmt.Sprintf("%08x-0000-4000-8000-123456789abc", uint32(time.Now().UnixNano()))
	name := "sql-editor-test-" + id
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	call := func(args ...string) string {
		t.Helper()
		b, e := exec.CommandContext(ctx, "docker", args...).CombinedOutput()
		if e != nil {
			t.Fatalf("격리 fixture docker %s 실패: %v %s", args[0], e, b)
		}
		return strings.TrimSpace(string(b))
	}
	runtime := call("run", "-d", "--name", name, "--network", "none", "--label", "db-fleetops.host-id=sql-editor-test", "--label", "db-fleetops.instance-id="+id, "--label", "db-fleetops.command-id=fixture", "-e", "MYSQL_ROOT_PASSWORD=fixture-only-password", "--tmpfs", "/var/lib/mysql", "--tmpfs", "/run", "mysql:8.4.13")
	t.Cleanup(func() { exec.Command("docker", "rm", "-f", runtime).Run() })
	root := func(query string) (string, error) {
		cmd := exec.CommandContext(ctx, "docker", "exec", "-i", runtime, "sh", "-c", `MYSQL_PWD=fixture-only-password exec mysql -uroot --protocol=TCP -h127.0.0.1 --batch --skip-column-names`)
		cmd.Stdin = strings.NewReader(query)
		b, e := cmd.Output()
		return strings.TrimSpace(string(b)), e
	}
	ready := false
	for i := 0; i < 80; i++ {
		if _, e := root("SELECT 1"); e == nil {
			ready = true
			break
		}
		time.Sleep(500 * time.Millisecond)
	}
	if !ready {
		t.Fatal("fixture not ready")
	}
	call("exec", runtime, "sh", "-c", "printf %s fixture-only-password > /run/fleetops-root; chmod 600 /run/fleetops-root")
	if _, e := root("CREATE DATABASE orders; CREATE TABLE orders.events(id BIGINT PRIMARY KEY); CREATE USER 'orders_app'@'%' IDENTIFIED BY 'fixture-service-password'; GRANT SELECT, INSERT, UPDATE, DELETE ON orders.* TO 'orders_app'@'%';"); e != nil {
		t.Fatal(e)
	}
	uuid, e := root("SELECT @@server_uuid")
	if e != nil {
		t.Fatal(e)
	}
	d := Docker{HostID: "sql-editor-test", HelperDirectory: dir}
	c := Command{ID: id, HostID: d.HostID, InstanceID: id, RuntimeID: runtime, ServerUUID: uuid, DatabaseName: "orders", ServiceUsername: "orders_app", SQL: "SELECT NULL, '', CAST(18446744073709551615 AS UNSIGNED), CAST('12345678901234567890.1234567890' AS DECIMAL(40,10))", Deadline: time.Now().Add(45 * time.Second)}
	r := d.Execute(ctx, c)
	if r.State != "SUCCEEDED" || !r.RuntimeStopped || !r.Result.HACompatible || len(r.Result.Rows) != 1 {
		t.Fatalf("SELECT result %+v", r)
	}
	row := r.Result.Rows[0]
	if row[0] != nil || *row[1] != "" || *row[2] != "18446744073709551615" || *row[3] != "12345678901234567890.1234567890" {
		t.Fatalf("precision: %+v", row)
	}
	// JSON의 HTML escape 최악 확장량과 진단 결과 반환 문장을 실제 helper로 검증한다.
	c.SQL = "SELECT '" + strings.Repeat("<", 65527) + "'"
	r = d.Execute(ctx, c)
	if r.State != "SUCCEEDED" || len(r.Result.Rows) != 1 || r.Result.Rows[0][0] == nil || len(*r.Result.Rows[0][0]) != 65527 {
		t.Fatalf("확장 JSON 결과: state=%s code=%s", r.State, r.Result.ErrorCode)
	}
	for _, query := range []string{"(SELECT 1 AS value)", "CHECK TABLE events", "ANALYZE TABLE events", "CHECKSUM TABLE events", "OPTIMIZE TABLE events"} {
		c.SQL = query
		r = d.Execute(ctx, c)
		if r.State != "SUCCEEDED" || len(r.Result.Columns) == 0 || len(r.Result.Rows) == 0 {
			t.Fatalf("진단 행 손실 %s: %+v", query, r)
		}
	}
	c.SQL = "GRANT TRIGGER ON orders.events TO 'orders_app'@'%'"
	r = d.Execute(ctx, c)
	if r.State != "SUCCEEDED" || !r.Result.HACompatible || len(r.Result.ServiceGrants) != 3 {
		t.Fatalf("grant %+v", r)
	}
	if _, e = root("REVOKE TRIGGER ON orders.events FROM 'orders_app'@'%'"); e != nil {
		t.Fatal(e)
	}
	if _, e = root(strings.Join(r.Result.ServiceGrants, ";")); e != nil {
		t.Fatal(e)
	}
	actual, e := root("SHOW GRANTS FOR 'orders_app'@'%'")
	if e != nil || !agentmysql.ServiceGrantsCompatible(strings.Split(actual, "\n"), "orders", "orders_app") {
		t.Fatalf("복원 %s %v", actual, e)
	}
	c.ServerUUID = "00000000-0000-4000-8000-000000000000"
	c.SQL = "INSERT INTO events VALUES (1)"
	r = d.Execute(ctx, c)
	if r.Result.ErrorCode != "SERVER_UUID_MISMATCH" {
		t.Fatalf("uuid %+v", r)
	}
	c.ServerUUID = uuid
	c.SQL = "SELECT SLEEP(10)"
	c.Deadline = time.Now().Add(200 * time.Millisecond)
	r = d.Execute(ctx, c)
	if r.State != "REQUIRES_INSPECTION" || !r.RuntimeStopped {
		t.Fatalf("timeout %+v", r)
	}
}
