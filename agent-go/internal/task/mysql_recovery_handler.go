package task

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"strings"
)

// RecoveryRunner는 복구 동작을 실행하고 통신 규약에 따른 결과 또는 실행 오류를 반환합니다.
type RecoveryRunner interface {
	Execute(context.Context, recovery.Request) (map[string]any, error)
}

// MySQLRecoveryHandler는 복구 작업과 동작의 일치 여부를 검증하고 저장할 복구 결과를 직렬화합니다.
type MySQLRecoveryHandler struct{ runner RecoveryRunner }

// NewMySQLRecoveryHandler는 지정한 백업 디렉터리를 기준으로 복구 핸들러를 생성합니다.
func NewMySQLRecoveryHandler(backupDirectory string) *MySQLRecoveryHandler {
	return &MySQLRecoveryHandler{runner: recovery.Runner{BackupDirectory: backupDirectory}}
}

// Supports는 카탈로그, 계획, 복원, 재생, 검증 복구 작업을 식별합니다.
func (h *MySQLRecoveryHandler) Supports(kind string) bool {
	switch kind {
	case "MYSQL_RECOVERY_CATALOG", "MYSQL_RECOVERY_PLAN", "MYSQL_RECOVERY_RESTORE", "MYSQL_RECOVERY_REPLAY", "MYSQL_RECOVERY_VERIFY":
		return true
	}
	return false
}

// Handle은 동작을 검증하고 재시도된 실행에서 복원 또는 재생을 차단합니다.
// 실행 오류는 JSON 오류 결과로 변환하며, 취소와 잘못된 요청은 Go 오류로 반환합니다.
func (h *MySQLRecoveryHandler) Handle(ctx context.Context, task port.Task) (string, error) {
	var req recovery.Request
	if err := json.Unmarshal([]byte(task.ParametersJSON), &req); err != nil {
		return "", fmt.Errorf("복구 Task JSON 오류")
	}
	if !h.Supports(task.TaskType) || task.TaskType != "MYSQL_RECOVERY_"+strings.ToUpper(req.Action) {
		return "", fmt.Errorf("복구 Task 동작 불일치")
	}
	if (req.Action == "restore" || req.Action == "replay") && task.ExecutionAttempt != 1 {
		return `{"error":"실행 지점 미확인 · 신규 인스턴스 재복구 필요"}`, nil
	}
	result, err := h.runner.Execute(ctx, req)
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	// 예상 가능한 실행 실패는 저장할 결과로 처리하며, 에이전트 폴링 루프를 종료하지 않도록 합니다.
	if err != nil {
		result = map[string]any{"error": err.Error()}
	}
	encoded, err := json.Marshal(result)
	return string(encoded), err
}

// ConfigureRuntime은 Agent 등록 후 확보한 호스트 식별을 실행 시작 전에 연결한다.
func (h *MySQLRecoveryHandler) ConfigureRuntime(directory string, runtime port.InstanceRuntime, hostID string) {
	h.runner = recovery.Runner{BackupDirectory: directory, Runtime: runtime, HostID: hostID}
}
