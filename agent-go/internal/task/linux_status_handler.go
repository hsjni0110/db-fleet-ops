package task

import (
	"context"
	"encoding/json"

	"db-fleetops-agent/internal/infra/linux"
	"db-fleetops-agent/internal/port"
)

// TaskTypeCollectLinuxStatus는 통신 규약에서 호스트 사용률 수집 작업을 식별합니다.
const TaskTypeCollectLinuxStatus = "COLLECT_LINUX_STATUS"

// LinuxStatusHandler는 호스트 사용률 수집 결과를 작업 결과 JSON으로 변환합니다.
type LinuxStatusHandler struct {
	collector *linux.LinuxStatusCollector
}

// NewLinuxStatusHandler는 호스트 사용률 작업에 전달받은 수집기를 사용하도록 설정합니다.
func NewLinuxStatusHandler(
	collector *linux.LinuxStatusCollector,
) *LinuxStatusHandler {
	return &LinuxStatusHandler{
		collector: collector,
	}
}

// Supports는 해당 작업이 Linux 상태 수집을 요청하는지 반환합니다.
func (h *LinuxStatusHandler) Supports(
	taskType string,
) bool {
	return taskType == TaskTypeCollectLinuxStatus
}

// Handle은 호스트 사용률을 수집해 직렬화하며, 수집 또는 인코딩 오류를 반환합니다.
func (h *LinuxStatusHandler) Handle(
	ctx context.Context,
	task port.Task,
) (string, error) {
	status, err := h.collector.Collect(ctx)

	if err != nil {
		return "", err
	}

	resultBytes, err := json.Marshal(status)

	if err != nil {
		return "", err
	}

	return string(resultBytes), nil
}
