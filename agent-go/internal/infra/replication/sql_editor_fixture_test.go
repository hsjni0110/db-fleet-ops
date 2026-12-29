package replication

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// 로컬 격리 fixture는 기존 사용자 인스턴스나 네트워크 이름을 참조하지 않는다.
func isolatedSQLGrantFixture(t *testing.T) port.InstanceRef {
	t.Helper()
	if os.Getenv("SQL_EDITOR_DOCKER") != "true" {
		t.Skip("격리 SQL Editor Docker 검증 전용")
	}
	name := fmt.Sprintf("sql-grant-test-%d", time.Now().UnixNano())
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, "docker", "run", "-d", "--name", name, "--network", "none", "-e", "MYSQL_ROOT_PASSWORD=fixture-only-password", "--tmpfs", "/var/lib/mysql", "--tmpfs", "/run", "mysql:8.4.13")
	b, err := cmd.Output()
	if err != nil {
		t.Fatal("fixture create", err)
	}
	id := strings.TrimSpace(string(b))
	t.Cleanup(func() { exec.Command("docker", "rm", "-f", id).Run() })
	if err = exec.CommandContext(ctx, "docker", "exec", id, "sh", "-c", "printf %s fixture-only-password > /run/fleetops-root; chmod 600 /run/fleetops-root").Run(); err != nil {
		t.Fatal(err)
	}
	ready := false
	for i := 0; i < 80; i++ {
		if rootSQL(ctx, id, strings.NewReader("SELECT 1;")) == nil {
			ready = true
			break
		}
		time.Sleep(500 * time.Millisecond)
	}
	if !ready {
		t.Fatal("fixture not ready")
	}
	if err = rootSQL(ctx, id, strings.NewReader("CREATE DATABASE orders; CREATE TABLE orders.pause_probe(id INT PRIMARY KEY); CREATE USER 'fleetops_admin'@'%' IDENTIFIED BY 'fixture-admin-password'; CREATE USER 'orders_app'@'%' IDENTIFIED BY 'replica-service-test'; GRANT SELECT,INSERT,UPDATE,DELETE ON orders.* TO 'orders_app'@'%';")); err != nil {
		t.Fatal(err)
	}
	return port.InstanceRef{RuntimeID: id}
}
func TestIsolatedSavedTriggerRestorationWithoutSource(t *testing.T) {
	target := isolatedSQLGrantFixture(t)
	r := transitionRequest{Target: target, DatabaseName: "orders", ServiceUsername: "orders_app", ServicePassword: "replica-service-test", ServiceGrants: []string{"GRANT USAGE ON *.* TO `orders_app`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `orders`.* TO `orders_app`@`%`", "GRANT TRIGGER ON `orders`.`pause_probe` TO `orders_app`@`%`"}}
	if err := prepareServiceAccount(context.Background(), r); err != nil {
		t.Fatal(err)
	}
	actual, err := accountRows(context.Background(), target.RuntimeID, "SHOW GRANTS FOR 'orders_app'@'%'")
	if err != nil || !sameGrants(actual, r.ServiceGrants) {
		t.Fatalf("원본 없이 TRIGGER 복원 실패: %v %v", actual, err)
	}
	r.Source = target
	if err := validateServiceAccounts(context.Background(), r); err != nil {
		t.Fatal(err)
	}
	if err := rootSQL(context.Background(), target.RuntimeID, strings.NewReader("GRANT CREATE ON orders.* TO 'orders_app'@'%';")); err != nil {
		t.Fatal(err)
	}
	if err := validateServiceAccounts(context.Background(), r); err == nil {
		t.Fatal("과도한 실제 권한을 허용")
	}
}
