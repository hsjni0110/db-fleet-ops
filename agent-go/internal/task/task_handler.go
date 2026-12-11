package task

import (
	"context"

	"db-fleetops-agent/internal/port"
)

// Handler는 작업 유형을 식별하고 JSON 매개변수에 따라 작업을 실행해 JSON 결과를 생성합니다.
type Handler interface {
	Supports(
		taskType string,
	) bool

	Handle(
		ctx context.Context,
		task port.Task,
	) (string, error)
}

// Dispatcher는 해당 작업 유형을 지원하는 첫 번째 등록 핸들러를 선택합니다.
type Dispatcher struct {
	handlers []Handler
}

// NewDispatcher는 작업을 실행하지 않고 호출 순서대로 핸들러를 등록합니다.
func NewDispatcher(
	handlers []Handler,
) *Dispatcher {
	return &Dispatcher{
		handlers: handlers,
	}
}

// Dispatch는 첫 번째로 일치하는 핸들러를 실행하며, 없으면 ErrUnsupportedTaskType을 반환합니다.
func (d *Dispatcher) Dispatch(
	ctx context.Context,
	task port.Task,
) (string, error) {
	for _, handler := range d.handlers {
		if handler.Supports(task.TaskType) {
			return handler.Handle(
				ctx,
				task,
			)
		}
	}

	return "", ErrUnsupportedTaskType{
		TaskType: task.TaskType,
	}
}

// ErrUnsupportedTaskType은 등록된 핸들러가 없는 작업 유형을 나타냅니다.
type ErrUnsupportedTaskType struct {
	TaskType string
}

// Error는 지원하지 않는 작업 유형을 읽기 쉬운 오류 메시지로 반환합니다.
func (e ErrUnsupportedTaskType) Error() string {
	return "unsupported task type: " + e.TaskType
}
