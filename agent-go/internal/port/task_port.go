package port

import (
	"context"
	"errors"
)

// ErrTaskExecutionConflict는 제어 서버가 해당 작업 실행 시도의 소유권을 인정하지 않았음을 나타냅니다.
var ErrTaskExecutionConflict = errors.New("task execution conflict")

// Task는 할당받은 실행 시도와 JSON 매개변수를 나타내며, 인증 정보는 별도로 조회합니다.
type Task struct {
	TaskID           int64
	TaskType         string
	ParametersJSON   string
	ExecutionAttempt int
	CredentialID     int64
}

// TaskCredential은 할당받은 작업 실행 시도에 사용하도록 허가된 DB 인증 정보를 담습니다.
type TaskCredential struct {
	ServiceUsername string
	ServicePassword string
	Username        string
	Password        string
}

// TaskPort는 작업을 할당받고 실행 권한을 갱신하며, 인증 정보를 조회하고 결과를 제어 서버에 보고합니다.
type TaskPort interface {
	// FetchNextTask는 작업 실행 시도를 할당받으며, 대기 중인 작업이 없으면 nil을 반환합니다.
	FetchNextTask(
		ctx context.Context,
	) (*Task, error)

	// RenewTaskLease는 해당 실행 시도의 임대 기간을 연장하며, 충돌은 실행 권한 상실을 뜻합니다.
	RenewTaskLease(
		ctx context.Context,
		taskID int64,
		executionAttempt int,
	) error

	// ResolveTaskCredential은 권한이 확인된 작업 실행 시도에 대해서만 인증 정보를 반환합니다.
	ResolveTaskCredential(ctx context.Context, taskID int64,
		executionAttempt int) (TaskCredential, error)

	// CompleteTask는 중복 처리를 막기 위한 보고 ID와 함께 성공 결과 JSON을 보고합니다.
	CompleteTask(
		ctx context.Context,
		taskID int64,
		executionAttempt int,
		resultReportID string,
		resultPayloadJSON string,
	) error

	// FailTask는 중복 처리를 막기 위한 보고 ID와 함께 실행 실패를 보고합니다.
	FailTask(
		ctx context.Context,
		taskID int64,
		executionAttempt int,
		resultReportID string,
		errorCode string,
		errorMessage string,
	) error
}
