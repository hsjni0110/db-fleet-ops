package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type dockerEffect struct{ name string }

func (d dockerEffect) Dispatch(ctx context.Context, task port.Task) (string, error) {
	var args []string
	switch task.TaskType {
	case "create":
		args = []string{"run", "-d", "--platform", "linux/amd64", "--name", d.name, "--network", "none", "--mount", "type=tmpfs,destination=/var/lib/mysql", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "mysql:8.0-debian"}
	case "replay":
		args = []string{"exec", d.name, "mysql", "-uroot", "-e", "CREATE DATABASE safety; CREATE TABLE safety.effects(id INT); INSERT INTO safety.effects VALUES(1)"}
	case "delete":
		args = []string{"rm", "-f", d.name}
	}
	out, err := exec.CommandContext(ctx, "docker", args...).CombinedOutput()
	if err != nil {
		fmt.Printf("test Docker error: %v: %s\n", err, out)
		return "", fmt.Errorf("%v: %s", err, out)
	}
	return `{"status":"DONE"}`, nil
}
func TestSafetyLostReplyDockerAndSQL(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("Docker 수용 테스트에서 실행")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	name := fmt.Sprintf("fleetops-step02-%d", time.Now().UnixNano())
	defer exec.Command("docker", "rm", "-f", name).Run()
	dir := filepath.Join(t.TempDir(), "commands")
	for i, kind := range []string{"create", "replay", "delete"} {
		task := port.Task{TaskID: int64(i + 1), ExecutionAttempt: 1, TaskType: kind, ParametersJSON: `{}`}
		first := &ManagedOperationExecutor{Directory: dir, Next: dockerEffect{name}}
		if _, err := first.Dispatch(ctx, task); err != nil {
			t.Fatal(err)
		}
		// 응답을 버린 뒤 새 실행기에서 같은 명령을 받는다.
		restarted := &ManagedOperationExecutor{Directory: dir, Next: dockerEffect{name}}
		if _, err := restarted.Dispatch(ctx, task); err != nil {
			t.Fatal(err)
		}
		if kind == "create" {
			ready := false
			for j := 0; j < 90; j++ {
				if exec.CommandContext(ctx, "docker", "exec", name, "mysqladmin", "ping", "-uroot", "--protocol=TCP", "--host=127.0.0.1", "--silent").Run() == nil {
					ready = true
					break
				}
				time.Sleep(time.Second)
			}
			if !ready {
				t.Fatal("MySQL 준비 실패")
			}
		}
		if kind == "replay" {
			out, err := exec.CommandContext(ctx, "docker", "exec", name, "mysql", "-uroot", "-Nse", "SELECT COUNT(*) FROM safety.effects").Output()
			if err != nil || strings.TrimSpace(string(out)) != "1" {
				t.Fatalf("중복 SQL: %s %v", out, err)
			}
		}
	}
	if exec.Command("docker", "inspect", name).Run() == nil {
		t.Fatal("삭제되지 않은 컨테이너")
	}
	t.Log("create=1 replayRows=1 delete=1")
}
