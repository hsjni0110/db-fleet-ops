package replication

import (
	"context"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"fmt"
	"regexp"
	"strings"
	"time"
)

var managedReplicationAccount = regexp.MustCompile(`^repl_[a-f0-9]{24}$`)

// 재현 가능한 관리형 계정과 권한만 허용한다. 운영자가 추가한 권한을 승격 과정에서 조용히 없애지 않는다.
func validateServiceAccounts(ctx context.Context, r transitionRequest, schemas ...string) error {
	return validateAccounts(ctx, r, true, schemas...)
}

// Replica에는 승격 시 만들 쓰기 계정이 없을 수 있다. 존재하는 계정의 범위는 동일하게 검증한다.
func validateAccounts(ctx context.Context, r transitionRequest, requireService bool, schemas ...string) error {
	if !schemaNamePattern.MatchString(r.ServiceUsername) || !schemaNamePattern.MatchString(r.DatabaseName) ||
		(r.ReadUsername != "" && (!schemaNamePattern.MatchString(r.ReadUsername) || r.ReadUsername == r.ServiceUsername)) {
		return fmt.Errorf("서비스 계정 식별 형식 오류")
	}
	if len(schemas) == 0 {
		schemas = []string{r.DatabaseName}
	}
	if _, err := userSchemaSet(schemas); err != nil {
		return err
	}
	rows, err := accountRows(ctx, r.Source.RuntimeID, "SELECT user,host FROM mysql.user ORDER BY user,host;")
	if err != nil {
		return err
	}
	foundService := false
	for _, row := range rows {
		fields := strings.Split(row, "\t")
		if len(fields) != 2 {
			return fmt.Errorf("계정 목록 형식 미확인")
		}
		user, host := fields[0], fields[1]
		switch user {
		case "root", "mysql.infoschema", "mysql.session", "mysql.sys", "fleetops_admin":
			continue
		}
		if host != "%" {
			return fmt.Errorf("미관리 서비스 계정 접속 범위 발견")
		}
		account := "`" + user + "`@`%`"
		var expected []string
		switch {
		case user == r.ServiceUsername:
			foundService = true
			expected = []string{"GRANT USAGE ON *.* TO " + account,
				"GRANT SELECT, INSERT, UPDATE, DELETE ON " + grantSchema(r.DatabaseName) + ".* TO " + account}
		case r.ReadUsername != "" && user == r.ReadUsername:
			expected = []string{"GRANT USAGE ON *.* TO " + account}
			for _, schema := range schemas {
				expected = append(expected, "GRANT SELECT ON "+grantSchema(schema)+".* TO "+account)
			}
		case managedReplicationAccount.MatchString(user):
			expected = []string{"GRANT REPLICATION SLAVE ON *.* TO " + account}
		default:
			return fmt.Errorf("미관리 서비스 계정 발견 · 자동 전환 범위 확인 필요")
		}
		if user == r.ServiceUsername && len(r.ServiceGrants) > 0 {
			if !agentmysql.ServiceGrantsCompatible(r.ServiceGrants, r.DatabaseName, r.ServiceUsername) {
				return fmt.Errorf("저장된 서비스 권한이 HA 호환 범위를 벗어남")
			}
			expected = r.ServiceGrants
		}
		actual, err := accountRows(ctx, r.Source.RuntimeID, "SHOW GRANTS FOR "+sqlLiteral(user)+"@'%';")
		matches := sameGrants(actual, expected)
		// 중지된 원본의 후보는 아직 복제되지 않은 TRIGGER만 부족할 수 있다. 저장된 권한 밖 확장은 거부한다.
		if !requireService && user == r.ServiceUsername && len(r.ServiceGrants) > 0 {
			matches = restorableServiceGrants(actual, expected, r.DatabaseName, r.ServiceUsername)
		}
		if err != nil || !matches {
			return fmt.Errorf("관리 프로필과 다른 서비스·읽기·복제 권한 발견 · 전환 중단")
		}
	}
	if requireService && !foundService {
		return fmt.Errorf("등록된 서비스 계정 없음")
	}
	return nil
}

func grantSchema(schema string) string {
	return "`" + strings.ReplaceAll(schema, "_", `\_`) + "`"
}

func sameGrants(actual, expected []string) bool {
	if len(actual) != len(expected) {
		return false
	}
	wanted := make(map[string]bool, len(expected))
	for _, grant := range expected {
		wanted[grant] = true
	}
	for _, grant := range actual {
		if !wanted[grant] {
			return false
		}
		delete(wanted, grant)
	}
	return len(wanted) == 0
}

func accountRows(ctx context.Context, container, query string) ([]string, error) {
	attempt, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	command := rootCommand(attempt, container, "mysql", "--batch", "--raw", "--skip-column-names", "--skip-reconnect")
	command.Stdin = strings.NewReader(query)
	raw, err := command.Output()
	if err != nil {
		return nil, fmt.Errorf("관리 계정 권한 조회 실패")
	}
	value := strings.TrimSpace(string(raw))
	if value == "" {
		return nil, nil
	}
	return strings.Split(value, "\n"), nil
}

// 저장된 실제 SHOW GRANTS만 재현하며 원본이 중지된 승격에서도 동일한 정책을 적용한다.
func serviceGrantSQL(r transitionRequest) (string, error) {
	if len(r.ServiceGrants) == 0 {
		return "", nil
	}
	if !agentmysql.ServiceGrantsCompatible(r.ServiceGrants, r.DatabaseName, r.ServiceUsername) {
		return "", fmt.Errorf("저장된 서비스 권한이 HA 호환 범위를 벗어남")
	}
	return strings.Join(r.ServiceGrants, "; ") + ";", nil
}

func restorableServiceGrants(actual, expected []string, schema, user string) bool {
	if !agentmysql.ServiceGrantsCompatible(actual, schema, user) || !agentmysql.ServiceGrantsCompatible(expected, schema, user) {
		return false
	}
	allowed := map[string]bool{}
	for _, grant := range expected {
		allowed[grant] = true
	}
	for _, grant := range actual {
		if !allowed[grant] {
			return false
		}
	}
	return true
}
