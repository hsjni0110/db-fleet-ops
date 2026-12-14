package recovery

import (
	"context"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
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

func (r Runner) restore(ctx context.Context, name string, req Request) (failure error) {
	runtime := r.Runtime
	hostID := r.HostID
	if runtime == nil {
		daemon, err := runtimeadapter.DaemonIdentity(ctx)
		if err != nil {
			return err
		}
		hostID = daemon
		runtime = &runtimeadapter.Docker{HostID: hostID}
	}
	image := recoveryImage
	if req.Backup.ServerVersion != "" {
		if req.Backup.ServerVersion == "8.4.13" {
			image = runtimeadapter.ManagedImage
		} else if !strings.HasPrefix(req.Backup.ServerVersion, "8.0.") {
			return fmt.Errorf("지원하지 않는 백업 버전")
		}
	}
	resource, err := runtime.Ensure(ctx, port.InstanceSpec{CommandID: req.CandidateID, HostID: hostID, InstanceID: req.CandidateID, VolumeID: req.CandidateID, ImageDigest: image, DatabaseName: req.Schema, NetworkMode: "none", CPU: "1", MemoryBytes: 1 << 30})
	defer func() {
		if failure != nil && resource.VolumeID != "" {
			failure = &resourceFailure{cause: failure, hostID: hostID, instanceID: req.CandidateID, resource: resource}
		}
	}()
	if err != nil {
		return err
	}
	ready := false
	for i := 0; i < readinessAttempts; i++ {
		if err := mysqlReady(ctx, name, req.Schema); err == nil {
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
	// 스키마 복구본은 원본 복제 멤버가 아니므로 원본 GTID를 실행 이력에 이식하지 않는다.
	for _, span := range spans {
		sql, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--skip-gtids", "--database="+req.Schema, fmt.Sprintf("--start-position=%d", span.Start), fmt.Sprintf("--stop-position=%d", span.End), filepath.Join(r.root(), m.ID, span.File)).Output()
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
