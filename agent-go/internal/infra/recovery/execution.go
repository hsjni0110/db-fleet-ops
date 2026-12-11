package recovery

import (
	"context"
	"encoding/json"
	"fmt"
	"os/exec"
	"path/filepath"
	"regexp"
	"time"
)

const (
	recoveryImage         = "mysql:8.0-debian"
	readinessAttempts     = 90
	readinessPollInterval = time.Second
)

func candidate(id string) (string, error) {
	if !regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`).MatchString(id) {
		return "", fmt.Errorf("복구 인스턴스 ID 오류")
	}
	return "fleetops-recovery-" + id, nil
}

func (r Runner) restore(ctx context.Context, name string, req Request) error {
	_, err := docker(ctx, nil, "run", "-d", "--name", name, "--label", "db-fleetops.recovery=true", "--label", fmt.Sprintf("db-fleetops.database-id=%d", req.DatabaseID), "--network", "none", "--platform", "linux/amd64", "--memory", "1g", "--cpus", "1", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE="+req.Schema, recoveryImage, "--skip-log-bin")
	if err != nil {
		return err
	}
	ready := false
	for i := 0; i < readinessAttempts; i++ {
		if _, err := mysql(ctx, name, req.Schema, "SELECT 1", nil); err == nil {
			ready = true
			break
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(readinessPollInterval):
		}
	}
	if !ready {
		return fmt.Errorf("복구 인스턴스 시작 실패")
	}
	data, err := r.backupFile(req.Backup)
	if err != nil {
		return err
	}
	if _, err := mysql(ctx, name, req.Schema, "", data); err != nil {
		return err
	}
	return nil
}

func (r Runner) replay(ctx context.Context, name string, req Request, m manifest) error {
	if _, err := docker(ctx, nil, "exec", name, "mkdir", "/tmp/fleetops-replay-started"); err != nil {
		return fmt.Errorf("binlog 중복 재생 차단 · 신규 인스턴스 복구 필요")
	}
	raw, _ := json.Marshal(req.Plan["ranges"])
	var spans []LogRange
	if json.Unmarshal(raw, &spans) != nil {
		return fmt.Errorf("binlog 범위 오류")
	}
	for _, span := range spans {
		sql, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--database="+req.Schema, fmt.Sprintf("--start-position=%d", span.Start), fmt.Sprintf("--stop-position=%d", span.End), filepath.Join(r.root(), m.ID, span.File)).Output()
		if err != nil {
			return fmt.Errorf("binlog 재생 SQL 생성 실패")
		}
		if _, err := mysql(ctx, name, req.Schema, "", sql); err != nil {
			return err
		}
	}
	if _, err := mysql(ctx, name, req.Schema, "DROP USER IF EXISTS 'fleetops_recovery_check'@'localhost'; CREATE USER 'fleetops_recovery_check'@'localhost'; GRANT SELECT ON "+quote(req.Schema)+".* TO 'fleetops_recovery_check'@'localhost'; SET GLOBAL super_read_only=ON", nil); err != nil {
		return err
	}
	return nil
}
