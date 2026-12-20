package recovery

import (
	"archive/tar"
	"bytes"
	"context"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"encoding/json"
	"fmt"
	"strings"
)

// 격리된 복구본만 인증 프로필을 바꾼다. 원격 연결은 호출자가 검증 후 따로 허용한다.
func PrepareCutoverCredentials(ctx context.Context, name, schema, password string) error {
	if len(password) < 12 {
		return fmt.Errorf("복구본 관리 인증 정보 미확인")
	}
	raw, err := docker(ctx, nil, "inspect", "--format", "{{json .NetworkSettings.Networks}}", name)
	var networks map[string]json.RawMessage
	if err != nil || json.Unmarshal(raw, &networks) != nil || len(networks) != 1 || networks["none"] == nil {
		return fmt.Errorf("복구본의 네트워크 격리 미확인")
	}
	grants, err := agentmysql.ManagedAdminGrants(schema)
	if err != nil {
		return err
	}
	literal := "'" + strings.ReplaceAll(password, "'", "''") + "'"
	statement := "SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; SET SESSION sql_log_bin=0; SET GLOBAL super_read_only=OFF; SET GLOBAL read_only=OFF; " +
		"CREATE USER 'fleetops_admin'@'%' IDENTIFIED BY " + literal + "; " + grants +
		"CREATE USER 'root'@'127.0.0.1' IDENTIFIED BY " + literal + "; GRANT ALL PRIVILEGES ON *.* TO 'root'@'127.0.0.1' WITH GRANT OPTION; GRANT SYSTEM_VARIABLES_ADMIN,SESSION_VARIABLES_ADMIN,BACKUP_ADMIN ON *.* TO 'root'@'127.0.0.1'; " +
		"DROP USER IF EXISTS 'root'@'%'; ALTER USER 'root'@'localhost' IDENTIFIED BY " + literal + "; SET PERSIST super_read_only=ON;"
	if _, err = mysql(ctx, name, schema, "", []byte(statement)); err != nil {
		return fmt.Errorf("격리 복구본 인증 준비 미완료 · 실제 상태 확인 필요")
	}
	var archive bytes.Buffer
	writer := tar.NewWriter(&archive)
	if err = writer.WriteHeader(&tar.Header{Name: "fleetops-root", Mode: 0600, Size: int64(len(password))}); err != nil {
		return err
	}
	if _, err = writer.Write([]byte(password)); err != nil {
		return err
	}
	if err = writer.Close(); err != nil {
		return err
	}
	if _, err = docker(ctx, archive.Bytes(), "cp", "-", name+":/run/"); err != nil {
		return fmt.Errorf("복구본 인증 파일 전달 실패")
	}
	output, err := mysql(ctx, name, schema, "SELECT @@super_read_only,(SELECT COUNT(*) FROM mysql.user WHERE user='root' AND host NOT IN ('localhost','127.0.0.1'))", nil)
	if err != nil || strings.TrimSpace(string(output)) != "1\t0" {
		return fmt.Errorf("복구본 인증·읽기 전용 상태 확인 실패")
	}
	return nil
}
