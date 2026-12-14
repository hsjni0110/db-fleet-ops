package task

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/port"
	"encoding/json"
)

// ArtifactRetirementHandler는 중앙에서 참조와 보존 정책을 확인한 정리 명령을 실행한다.
type ArtifactRetirementHandler struct{ Runner recovery.Runner }

func (h *ArtifactRetirementHandler) Supports(kind string) bool {
	return kind == "MYSQL_ARTIFACT_DELETE"
}
func (h *ArtifactRetirementHandler) Handle(ctx context.Context, t port.Task) (string, error) {
	var input recovery.Retirement
	if err := json.Unmarshal([]byte(t.ParametersJSON), &input); err != nil {
		return "", err
	}
	result, err := h.Runner.Retire(ctx, input)
	if err != nil {
		result = map[string]any{"error": "정리 미완료 · 소유권·파일·실행 기록 확인 필요"}
	}
	encoded, err := json.Marshal(result)
	return string(encoded), err
}
func (h *ArtifactRetirementHandler) Reconcile(ctx context.Context, t port.Task) (string, bool) {
	if !h.Supports(t.TaskType) {
		return "", false
	}
	var input recovery.Retirement
	if json.Unmarshal([]byte(t.ParametersJSON), &input) != nil {
		return "", false
	}
	result, err := h.Runner.InspectRetirement(input)
	if err != nil {
		return "", false
	}
	encoded, err := json.Marshal(result)
	return string(encoded), err == nil
}
