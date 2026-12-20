package recovery

import (
	"bytes"
	"context"
	"database/sql"
	"fmt"
	mysqlDriver "github.com/go-sql-driver/mysql"
	"os"
	"os/exec"
	"strings"
	"time"
)

const (
	sourceConnectTimeout = 5 * time.Second
	sourceReadTimeout    = 30 * time.Second
)

func docker(ctx context.Context, data []byte, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stdin = bytes.NewReader(data)
	out, err := cmd.Output()
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("Agent 실행 오류 · Docker·복구 DB 연결 및 권한 확인 필요")
	}
	return out, nil
}
func quote(name string) string { return "`" + strings.ReplaceAll(name, "`", "``") + "`" }
func sourceDB(ctx context.Context, req Request) (*sql.DB, error) {
	cfg := mysqlDriver.NewConfig()
	cfg.User = req.Username
	cfg.Passwd = req.Password
	cfg.Net = "tcp"
	cfg.Addr = fmt.Sprintf("%s:%d", req.Host, req.Port)
	cfg.DBName = req.Schema
	cfg.Timeout = sourceConnectTimeout
	cfg.ReadTimeout = sourceReadTimeout
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return nil, fmt.Errorf("원본 DB 연결 설정 오류")
	}
	if err = db.PingContext(ctx); err != nil {
		db.Close()
		return nil, fmt.Errorf("원본 DB 연결·권한 확인 필요")
	}
	return db, nil
}
func remoteDefaults(req Request) (string, error) {
	f, err := os.CreateTemp("", "recovery-client-*.cnf")
	if err != nil {
		return "", err
	}
	esc := func(s string) string {
		return strings.NewReplacer("\\", "\\\\", "\"", "\\\"", "\n", "\\n", "\r", "\\r").Replace(s)
	}
	_, err = fmt.Fprintf(f, "[client]\nhost=\"%s\"\nport=%d\nuser=\"%s\"\npassword=\"%s\"\n", esc(req.Host), req.Port, esc(req.Username), esc(req.Password))
	f.Close()
	if err != nil {
		os.Remove(f.Name())
		return "", err
	}
	return f.Name(), nil
}
func mysql(ctx context.Context, name, schema, query string, data []byte) ([]byte, error) {
	args := []string{"exec", "-i", name, "sh", "-c", `if [ -f /run/fleetops-root ]; then export MYSQL_PWD="$(cat /run/fleetops-root)"; fi; exec "$@"`, "fleetops", "mysql", "-uroot", "--batch", "--skip-column-names", "--binary-mode", schema}
	if query != "" {
		args = append(args, "-e", query)
	}
	return docker(ctx, data, args...)
}

// 초기화용 임시 서버는 TCP를 열지 않으므로 최종 서버의 연결 가능 여부를 확인한다.
func mysqlReady(ctx context.Context, name, schema string) error {
	_, err := docker(ctx, nil, "exec", name, "mysql", "--protocol=TCP", "--host=127.0.0.1", "--connect-timeout=2", "-uroot", schema, "-e", "SELECT 1")
	return err
}
