package recovery

import (
	"context"
	"encoding/json"
	"fmt"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	maxRuleQueryBytes        = 8000
	maxRuleTimeoutMillis     = 30000
	defaultRuleTimeoutMillis = 5000
	ruleCommandGraceMillis   = 1000
)

func verify(ctx context.Context, name string, req Request) (map[string]any, error) {
	identity, err := mysql(ctx, name, req.Schema, "SELECT @@server_uuid,@@super_read_only", nil)
	if err != nil {
		return nil, err
	}
	if !strings.HasSuffix(strings.TrimSpace(string(identity)), "\t1") {
		return map[string]any{"error": "복구 인스턴스 쓰기 허용 상태 · 검증 무효", "invalidated": true}, nil
	}
	checks := []map[string]any{}
	snapshots := map[string]string{}
	tables := []string{}
	for table := range req.Backup.Tables {
		tables = append(tables, table)
	}
	sort.Strings(tables)
	for _, table := range tables {
		check, err := verifyTable(ctx, name, req.Schema, table, snapshots)
		if err != nil {
			return nil, err
		}
		checks = append(checks, check)
	}
	for _, rule := range req.Backup.Rules {
		value, ruleErr := verifyRule(ctx, name, req.Schema, rule)
		check := map[string]any{"key": "rule:" + rule.Code, "label": rule.Name, "actual": value}
		if ruleErr != nil {
			check["error"] = ruleErr.Error()
			check["actual"] = nil
		}
		checks = append(checks, check)
	}
	checks = append(checks, map[string]any{"key": "technical", "label": "테이블 무결성", "actual": "통과"})
	encoded, _ := json.Marshal(map[string]any{"identity": string(identity), "data": snapshots})
	return map[string]any{"candidateId": req.CandidateID, "fingerprint": hash(encoded), "checks": checks}, nil
}

var countQuery = regexp.MustCompile(`(?is)^SELECT\s+COUNT\s*\(`)
var unsafeQuery = regexp.MustCompile(`(?is);|--|#|/\*|\b(INTO|OUTFILE|DUMPFILE|LOAD_FILE|SLEEP|BENCHMARK|GET_LOCK|RELEASE_LOCK|FOR\s+UPDATE|LOCK\s+IN)\b`)

func validateRuleQuery(query string) error {
	if len(query) > maxRuleQueryBytes || !countQuery.MatchString(strings.TrimSpace(query)) || unsafeQuery.MatchString(query) {
		return fmt.Errorf("SELECT COUNT(*) 단일 쿼리 필요")
	}
	return nil
}
func verifyRule(ctx context.Context, name, schema string, rule Rule) (string, error) {
	query := strings.TrimSpace(rule.Query)
	if err := validateRuleQuery(query); err != nil {
		return "", err
	}
	timeout := rule.TimeoutMillis
	if timeout <= 0 || timeout > maxRuleTimeoutMillis {
		timeout = defaultRuleTimeoutMillis
	}
	ctx, cancel := context.WithTimeout(ctx, time.Duration(timeout+ruleCommandGraceMillis)*time.Millisecond)
	defer cancel()
	statement := fmt.Sprintf("SET SESSION MAX_EXECUTION_TIME=%d; START TRANSACTION READ ONLY; %s; ROLLBACK", timeout, query)
	output, err := docker(ctx, nil, "exec", name, "mysql", "-ufleetops_recovery_check", "--batch", "--skip-column-names", "--binary-mode", schema, "-e", statement)
	if err != nil {
		return "", fmt.Errorf("규칙 SQL 실행 실패. 구문, 테이블, 컬럼 및 실행 시간 확인 필요")
	}
	value := strings.TrimSpace(string(output))
	count, err := strconv.ParseInt(value, 10, 64)
	if err != nil || count < 0 {
		return "", fmt.Errorf("0 이상 정수 한 개 반환 필요")
	}
	return value, nil
}

func verifyTable(ctx context.Context, name, schema, table string, snapshots map[string]string) (map[string]any, error) {
	count, err := mysql(ctx, name, schema, "SELECT COUNT(*) FROM "+quote(table), nil)
	if err != nil {
		return nil, err
	}
	check := map[string]any{"key": "rows:" + table, "label": table + " 행 수", "actual": strings.TrimSpace(string(count))}
	columns, err := mysql(ctx, name, schema, "SHOW COLUMNS FROM "+quote(table), nil)
	if err != nil {
		return nil, err
	}
	expressions := []string{}
	for _, line := range strings.Split(strings.TrimSpace(string(columns)), "\n") {
		field := strings.Split(line, "\t")[0]
		expressions = append(expressions, "IF("+quote(field)+" IS NULL,NULL,HEX(CAST("+quote(field)+" AS BINARY)))")
	}
	data, err := mysql(ctx, name, schema, "SELECT JSON_ARRAY("+strings.Join(expressions, ",")+") FROM "+quote(table), nil)
	if err != nil {
		return nil, err
	}
	definition, err := mysql(ctx, name, schema, "SHOW CREATE TABLE "+quote(table), nil)
	if err != nil {
		return nil, err
	}
	snapshots["schema:"+table] = string(definition)
	lines := strings.Split(string(data), "\n")
	sort.Strings(lines)
	snapshots[table] = strings.Join(lines, "\n")
	result, err := mysql(ctx, name, schema, "CHECK TABLE "+quote(table), nil)
	if err != nil || !strings.Contains(string(result), "\tstatus\tOK") {
		return nil, fmt.Errorf("테이블 무결성 검사 실패: %s", table)
	}
	return check, nil
}
