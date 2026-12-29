package backup

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestDumpRestoresWithoutLockTablesPrivilege(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("격리 MySQL Docker 수용 테스트 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	name := fmt.Sprintf("fleetops-backup-lock-test-%d", time.Now().UnixNano())
	image := "mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902"
	run := exec.CommandContext(ctx, "docker", "run", "-d", "--name", name, "-e", "MYSQL_ROOT_PASSWORD=fixture-only-password", image)
	if out, err := run.CombinedOutput(); err != nil {
		t.Fatalf("fixture 실행: %v %s", err, out)
	}
	t.Cleanup(func() {
		if out, err := exec.Command("docker", "rm", "-f", "-v", name).CombinedOutput(); err != nil {
			t.Errorf("fixture 정리: %v %s", err, out)
		}
	})
	sql := func(user, input string) ([]byte, error) {
		cmd := exec.CommandContext(ctx, "docker", "exec", "-i", "-e", "MYSQL_PWD=fixture-only-password", name, "mysql", "--protocol=TCP", "-h127.0.0.1", "-u"+user, "--batch", "--skip-column-names")
		cmd.Stdin = strings.NewReader(input)
		return cmd.CombinedOutput()
	}
	ready := false
	for i := 0; i < 60; i++ {
		if _, err := sql("root", "SELECT 1"); err == nil {
			ready = true
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		case <-time.After(time.Second):
		}
	}
	if !ready {
		t.Fatal("MySQL 준비 시간 초과")
	}
	setup := "CREATE DATABASE source_test; CREATE DATABASE restore_test; CREATE TABLE source_test.orders(id INT PRIMARY KEY, amount INT); INSERT INTO source_test.orders VALUES(1,100),(2,200); CREATE USER 'restore_admin'@'%' IDENTIFIED BY 'fixture-only-password'; GRANT SELECT,INSERT,UPDATE,DELETE,CREATE,DROP,ALTER,INDEX ON *.* TO 'restore_admin'@'%';"
	if out, err := sql("root", setup); err != nil {
		t.Fatalf("fixture 초기화: %v %s", err, out)
	}
	dump := func(options []string) string {
		args := []string{"exec", "-e", "MYSQL_PWD=fixture-only-password", name, "mysqldump", "--protocol=TCP", "-h127.0.0.1", "-uroot"}
		args = append(args, options...)
		args = append(args, "source_test")
		out, err := exec.CommandContext(ctx, "docker", args...).Output()
		if err != nil {
			t.Fatal(err)
		}
		return string(out)
	}
	defaults := logicalDumpArguments("unused")[1:]
	original := []string{}
	for _, option := range defaults {
		if option != "--skip-add-locks" && option != "--skip-disable-keys" {
			original = append(original, option)
		}
	}
	if out, err := sql("restore_admin", "USE restore_test;\n"+dump(original)); err == nil || !strings.Contains(string(out), "ERROR 1044") {
		t.Fatalf("기존 덤프의 잠금 권한 오류가 재현되지 않음: %v %s", err, out)
	}
	fixed := dump(defaults)
	if strings.Contains(fixed, "LOCK TABLES") || strings.Contains(fixed, "DISABLE KEYS") {
		t.Fatal("복원에 불필요한 잠금 구문 생성")
	}
	if out, err := sql("restore_admin", "USE restore_test;\n"+fixed); err != nil {
		t.Fatalf("수정 덤프 복원 실패: %v %s", err, out)
	}
	if out, err := sql("restore_admin", "SELECT COUNT(*),SUM(amount) FROM restore_test.orders"); err != nil || strings.TrimSpace(string(out)) != "2\t300" {
		t.Fatalf("복원 데이터 불일치: %v %s", err, out)
	}
}
