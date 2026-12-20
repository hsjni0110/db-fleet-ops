package recovery

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
)

// VerifyCutoverCandidate는 승인된 전체 복구 범위와 현재 데이터를 대조한다. replay는 수행하지 않는다.
func VerifyCutoverCandidate(ctx context.Context, name string, request Request, approvedFingerprint string) (map[string]any, error) {
	if approvedFingerprint == "" || len(request.Backup.Tables) == 0 {
		return nil, fmt.Errorf("승인된 복구본 식별값과 전체 테이블 범위가 필요합니다")
	}
	schemas, err := mysql(ctx, name, request.Schema, "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY schema_name", nil)
	if err != nil || strings.TrimSpace(string(schemas)) != request.Schema {
		return nil, fmt.Errorf("승인 범위 밖의 스키마 또는 전체 서비스 범위 미확인")
	}
	tables, err := mysql(ctx, name, request.Schema, "SHOW FULL TABLES", nil)
	if err != nil {
		return nil, fmt.Errorf("복구본 전체 테이블 확인 실패")
	}
	rows := strings.Split(strings.TrimSpace(string(tables)), "\n")
	if len(rows) != len(request.Backup.Tables) {
		return nil, fmt.Errorf("승인 이후 복구본 테이블 범위 변경")
	}
	for _, row := range rows {
		columns := strings.Split(row, "\t")
		if len(columns) != 2 || columns[1] != "BASE TABLE" {
			return nil, fmt.Errorf("승인 범위 밖의 테이블 유형")
		}
		if _, included := request.Backup.Tables[columns[0]]; !included {
			return nil, fmt.Errorf("승인에 포함되지 않은 테이블")
		}
	}
	result, err := verify(ctx, name, request)
	if err != nil || result["fingerprint"] != approvedFingerprint {
		return nil, fmt.Errorf("승인 이후 복구본 데이터·스키마 또는 쓰기 상태 변경")
	}
	raw, err := json.Marshal(request.Plan["expectations"])
	var expected map[string]string
	if err != nil || json.Unmarshal(raw, &expected) != nil || expected["technical"] == "" || len(expected) < 2 {
		return nil, fmt.Errorf("승인 계획의 업무 검증 기대값 미확인")
	}
	checks, ok := result["checks"].([]map[string]any)
	if !ok || len(checks) != len(expected) {
		return nil, fmt.Errorf("승인 계획의 업무 검증 범위 불일치")
	}
	for _, check := range checks {
		key, _ := check["key"].(string)
		value, exists := expected[key]
		if !exists || check["error"] != nil || check["actual"] != value {
			return nil, fmt.Errorf("전환 직전 업무 검증 미통과")
		}
	}
	return result, nil
}
