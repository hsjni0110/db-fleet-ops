package replication

import (
	"bytes"
	"context"
	"database/sql"
	"fmt"
	"io"
	"os/exec"
	"regexp"
	"strings"
	"time"

	driver "github.com/go-sql-driver/mysql"
)

func openDatabase(host, username, password string) (*sql.DB, error) {
	cfg := driver.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr = username, password, "tcp", host+":3306"
	cfg.Timeout = 3 * time.Second
	cfg.ReadTimeout = 5 * time.Second
	cfg.WriteTimeout = 5 * time.Second
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(4)
	db.SetMaxIdleConns(0)
	return db, nil
}

func rootCommand(ctx context.Context, container, program string, args ...string) *exec.Cmd {
	// 비밀은 root 전용 파일에서 읽는다. SQL·비밀번호를 argv 또는 오류 결과에 넣지 않는다.
	command := []string{"exec", "-i", container, "sh", "-c", `export MYSQL_PWD="$(cat /run/fleetops-root)"; exec "$@"`, "fleetops", program, "--protocol=TCP", "-h127.0.0.1", "-uroot"}
	return exec.CommandContext(ctx, "docker", append(command, args...)...)
}

func rootSQL(ctx context.Context, container string, input io.Reader) error {
	command := rootCommand(ctx, container, "mysql", "--connect-timeout=2", "--batch", "--skip-reconnect", "--binary-mode")
	command.Stdin = input
	var diagnostic bytes.Buffer
	command.Stderr = &diagnostic
	if err := command.Run(); err != nil {
		code := regexp.MustCompile(`ERROR [0-9]+`).FindString(diagnostic.String())
		return fmt.Errorf("Replica SQL 실행 미완료 (%s): 컨테이너와 실행 원장 확인 필요", code)
	}
	return nil
}

func waitForServer(ctx context.Context, container string) error {
	ctx, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	for {
		attempt, stop := context.WithTimeout(ctx, 3*time.Second)
		err := rootSQL(attempt, container, strings.NewReader("SELECT 1;"))
		stop()
		if err == nil {
			return nil
		}
		select {
		case <-ctx.Done():
			return fmt.Errorf("Replica 시작 시간 초과")
		case <-time.After(time.Second):
		}
	}
}

func sqlLiteral(value string) string { return "'" + strings.ReplaceAll(value, "'", "''") + "'" }
func identifier(value string) string { return "`" + strings.ReplaceAll(value, "`", "``") + "`" }
