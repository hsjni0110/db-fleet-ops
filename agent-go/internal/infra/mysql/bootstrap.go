package mysql

import (
	"bytes"
	"context"
	"database/sql"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	driver "github.com/go-sql-driver/mysql"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

type Bootstrap struct {
	Runtime         port.InstanceRuntime
	HostID, Network string
}
type ProvisionRequest struct {
	InstanceID         string `json:"instanceId"`
	VolumeID           string `json:"volumeId"`
	HostID             string `json:"hostId"`
	CommandID          string `json:"commandId"`
	ProfileID          string `json:"profileId"`
	DatabaseName       string `json:"databaseName"`
	Username           string `json:"username"`
	Password           string `json:"password"`
	ServiceUsername    string `json:"serviceUsername"`
	ServicePassword    string `json:"servicePassword"`
	RuntimeID          string `json:"runtimeId"`
	ExpectedServerUUID string `json:"expectedServerUuid"`
}

func (b *Bootstrap) Supports(kind string) bool {
	return kind == "MYSQL_INSTANCE_PROVISION" || kind == "MYSQL_INSTANCE_RETIRE"
}
func (b *Bootstrap) Handle(ctx context.Context, task port.Task) (string, error) {
	var r ProvisionRequest
	if json.Unmarshal([]byte(task.ParametersJSON), &r) != nil || b.Runtime == nil || b.HostID == "" || r.HostID != b.HostID || r.VolumeID != r.InstanceID || r.CommandID == "" {
		return "", fmt.Errorf("%w: 구축 대상 식별 오류", port.ErrNoSideEffect)
	}
	result := map[string]any{"instanceId": r.InstanceID, "volumeId": r.VolumeID, "hostId": r.HostID, "verified": false}
	finish := func() (string, error) { data, e := json.Marshal(result); return string(data), e }
	if task.TaskType == "MYSQL_INSTANCE_RETIRE" {
		ref := port.InstanceRef{HostID: r.HostID, InstanceID: r.InstanceID, VolumeID: r.VolumeID, CommandID: r.CommandID, RuntimeID: r.RuntimeID}
		result["runtimeId"] = r.RuntimeID
		if err := b.Runtime.Stop(ctx, ref); err != nil {
			result["error"] = "소유 자원 중지 확인 실패"
			return finish()
		}
		if err := b.Runtime.Remove(ctx, ref); err != nil {
			result["error"] = "소유 컨테이너 제거 확인 실패"
			return finish()
		}
		result["verified"] = true
		result["state"] = "STOPPED"
		return finish()
	}
	validName := regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
	if r.ProfileID != "mysql-8.4.13" || r.Username != "fleetops_admin" || r.Password == "" || !validName.MatchString(r.ServiceUsername) || r.ServiceUsername == "root" || r.ServiceUsername == "fleetops_admin" || len(r.ServicePassword) < 12 {
		return "", fmt.Errorf("%w: 구축 프로필 또는 계정 오류", port.ErrNoSideEffect)
	}
	network := b.Network
	if network == "" {
		network = "fleetops-managed"
	}
	resource, err := b.Runtime.Ensure(ctx, port.InstanceSpec{ProfileID: r.ProfileID, CommandID: r.CommandID, HostID: r.HostID, InstanceID: r.InstanceID, VolumeID: r.VolumeID, ImageDigest: runtimeadapter.ManagedImage, DatabaseName: r.DatabaseName, CPU: "1", MemoryBytes: 1 << 30, NetworkMode: network, RootPassword: r.Password})
	result["runtimeId"] = resource.RuntimeID
	result["publishedPort"] = resource.PublishedPort
	if err != nil {
		result["error"] = "컨테이너 생성 미완료 · 보존 자원 확인 필요"
		return finish()
	}
	if err = b.initialize(ctx, resource.RuntimeID, r); err != nil {
		result["error"] = "MySQL 초기화 또는 계정 검증 실패"
		return finish()
	}
	uuid, err := VerifyManaged(ctx, "fleetops-db-"+r.InstanceID, 3306, r)
	if err != nil {
		result["error"] = "설정·서비스 SQL·권한 검증 실패"
		return finish()
	}
	result["verified"] = true
	result["serverUuid"] = uuid
	result["state"] = "AVAILABLE"
	return finish()
}
func rootSQL(ctx context.Context, container, query string) error {
	// 비밀번호는 컨테이너의 root 전용 파일에서 읽고 argv·결과에는 포함하지 않는다.
	cmd := exec.CommandContext(ctx, "docker", "exec", "-i", container, "sh", "-c", `MYSQL_PWD="$(cat /run/fleetops-root)" exec mysql --protocol=TCP -h127.0.0.1 --connect-timeout=2 -uroot --batch --skip-reconnect`)
	cmd.Stdin = strings.NewReader(query)
	return cmd.Run()
}
func literal(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }
func (b *Bootstrap) initialize(ctx context.Context, container string, r ProvisionRequest) error {
	ready := false
	for i := 0; i < 90; i++ {
		attempt, cancel := context.WithTimeout(ctx, 3*time.Second)
		err := rootSQL(attempt, container, "SELECT 1;")
		cancel()
		if err == nil {
			ready = true
			break
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
	if !ready {
		return fmt.Errorf("MySQL 최종 서버 준비 시간 초과")
	}
	// 스키마 권한의 밑줄을 패턴이 아닌 실제 이름으로 제한한다.
	schema := "`" + strings.ReplaceAll(r.DatabaseName, "_", `\_`) + "`"
	grants, err := ManagedAdminGrants(r.DatabaseName)
	if err != nil {
		return err
	}
	query := "SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; CREATE USER 'fleetops_admin'@'%' IDENTIFIED BY " + literal(r.Password) + "; " + grants +
		"CREATE USER " + literal(r.ServiceUsername) + "@'%' IDENTIFIED BY " + literal(r.ServicePassword) + "; " +
		"GRANT SELECT, INSERT, UPDATE, DELETE ON " + schema + ".* TO " + literal(r.ServiceUsername) + "@'%';"
	return rootSQL(ctx, container, query)
}

// ManagedAdminGrants는 신규 구축과 Replica 승격에 같은 관리 권한 프로필을 적용한다.
func ManagedAdminGrants(databaseName string) (string, error) {
	if !regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`).MatchString(databaseName) {
		return "", fmt.Errorf("관리 권한 대상 스키마 형식 오류")
	}
	schema := "`" + strings.ReplaceAll(databaseName, "_", `\_`) + "`"
	return "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, INDEX, RELOAD, PROCESS, REPLICATION CLIENT, REPLICATION SLAVE ON *.* TO 'fleetops_admin'@'%'; " +
		"GRANT EVENT, TRIGGER, SHOW VIEW ON " + schema + ".* TO 'fleetops_admin'@'%'; " +
		"GRANT SYSTEM_VARIABLES_ADMIN, SESSION_VARIABLES_ADMIN, BACKUP_ADMIN ON *.* TO 'fleetops_admin'@'%'; ", nil
}

func openManaged(ctx context.Context, host string, port int, username, password, schema string) (*sql.DB, error) {
	cfg := driver.NewConfig()
	cfg.User = username
	cfg.Passwd = password
	cfg.Net = "tcp"
	cfg.Addr = fmt.Sprintf("%s:%d", host, port)
	cfg.DBName = schema
	cfg.Timeout = 3 * time.Second
	cfg.ReadTimeout = 5 * time.Second
	cfg.WriteTimeout = 5 * time.Second
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(0)
	if err = db.PingContext(ctx); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

// VerifyManaged는 실제 연결에서 설정, 제한된 서비스 권한, SQL 읽기/쓰기를 검증한다.
func VerifyManaged(ctx context.Context, host string, port int, r ProvisionRequest) (string, error) {
	admin, err := openManaged(ctx, host, port, r.Username, r.Password, r.DatabaseName)
	if err != nil {
		return "", err
	}
	defer admin.Close()
	var uuid, version, gtid, consistency, format string
	var logbin, syncbin, flush, readonly int
	err = admin.QueryRowContext(ctx, "SELECT @@server_uuid,@@version,@@gtid_mode,@@enforce_gtid_consistency,@@binlog_format,@@log_bin,@@sync_binlog,@@innodb_flush_log_at_trx_commit,@@super_read_only").Scan(&uuid, &version, &gtid, &consistency, &format, &logbin, &syncbin, &flush, &readonly)
	if err != nil || !strings.HasPrefix(version, "8.4.13") || gtid != "ON" || consistency != "ON" || format != "ROW" || logbin != 1 || syncbin != 1 || flush != 1 || readonly != 0 {
		return "", fmt.Errorf("지원 프로필 설정 불일치")
	}
	service, err := openManaged(ctx, host, port, r.ServiceUsername, r.ServicePassword, r.DatabaseName)
	if err != nil {
		return "", err
	}
	defer service.Close()
	rows, err := service.QueryContext(ctx, "SHOW GRANTS")
	if err != nil {
		return "", err
	}
	expected := "GRANT SELECT, INSERT, UPDATE, DELETE ON `" + strings.ReplaceAll(r.DatabaseName, "_", `\_`) + "`.* TO `" + r.ServiceUsername + "`@`%`"
	grants := 0
	found := false
	for rows.Next() {
		var grant string
		if err = rows.Scan(&grant); err != nil {
			rows.Close()
			return "", err
		}
		grants++
		if grant == expected {
			found = true
		} else if !strings.HasPrefix(grant, "GRANT USAGE ON *.* TO ") {
			rows.Close()
			return "", fmt.Errorf("서비스 권한 초과")
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil || !found || grants != 2 {
		return "", fmt.Errorf("서비스 권한 불일치")
	}
	// 검증 데이터는 전용 테이블에서만 만들고 끝나면 제거한다.
	table := "`_fleetops_bootstrap_probe`"
	if _, err = admin.ExecContext(ctx, "CREATE TABLE "+table+" (id INT PRIMARY KEY, payload VARBINARY(32))"); err != nil {
		return "", err
	}
	defer admin.ExecContext(context.WithoutCancel(ctx), "DROP TABLE "+table)
	tx, err := service.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	payload := []byte("fleetops-service-write")
	if _, err = tx.ExecContext(ctx, "INSERT INTO "+table+" VALUES(1,?)", payload); err != nil {
		return "", err
	}
	var received []byte
	if err = tx.QueryRowContext(ctx, "SELECT payload FROM "+table+" WHERE id=1").Scan(&received); err != nil || !bytes.Equal(payload, received) {
		return "", fmt.Errorf("서비스 SQL 검증 실패")
	}
	if err = tx.Commit(); err != nil {
		return "", err
	}
	observed, err := (InstanceProbe{}).Probe(ctx, portTarget(host, port, r))
	if err != nil || observed != uuid {
		return "", fmt.Errorf("독립 관측 대상 불일치")
	}
	return uuid, nil
}
func portTarget(host string, p int, r ProvisionRequest) port.ObservationTarget {
	return port.ObservationTarget{Host: host, Port: p, DatabaseName: r.DatabaseName, Username: r.Username, Password: r.Password}
}
