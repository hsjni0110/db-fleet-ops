package task

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"strings"
)

type RecoveryRunner interface {
	Execute(context.Context, recovery.Request) (map[string]any, error)
}
type MySQLRecoveryHandler struct{ runner RecoveryRunner }

func NewMySQLRecoveryHandler(backupDirectory string) *MySQLRecoveryHandler {
	return &MySQLRecoveryHandler{runner: recovery.Runner{BackupDirectory: backupDirectory}}
}
func (h *MySQLRecoveryHandler) Supports(kind string) bool {
	switch kind {
	case "MYSQL_RECOVERY_CATALOG", "MYSQL_RECOVERY_PLAN", "MYSQL_RECOVERY_RESTORE", "MYSQL_RECOVERY_REPLAY", "MYSQL_RECOVERY_VERIFY":
		return true
	}
	return false
}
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
	// Expected execution failures are durable results; they must not terminate the Agent poll loop.
	if err != nil {
		result = map[string]any{"error": err.Error()}
	}
	encoded, err := json.Marshal(result)
	return string(encoded), err
}
