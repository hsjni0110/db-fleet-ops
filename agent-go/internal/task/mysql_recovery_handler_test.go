package task

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/port"
	"errors"
	"strings"
	"testing"
)

type recoveryStub struct {
	calls int
	err   error
}

func (s *recoveryStub) Execute(ctx context.Context, r recovery.Request) (map[string]any, error) {
	s.calls++
	return map[string]any{"candidateId": r.CandidateID}, s.err
}
func TestRecoveryMutatingRetriesNeverReachRunner(t *testing.T) {
	for _, action := range []string{"restore", "replay"} {
		stub := &recoveryStub{}
		h := &MySQLRecoveryHandler{runner: stub}
		result, err := h.Handle(context.Background(), port.Task{TaskType: "MYSQL_RECOVERY_" + strings.ToUpper(action), ParametersJSON: `{"action":"` + action + `"}`, ExecutionAttempt: 2})
		if err != nil || stub.calls != 0 || !strings.Contains(result, "error") {
			t.Fatalf("unsafe retry: %s %v", result, err)
		}
	}
}
func TestRecoveryReadOnlyRetryAndFailureReport(t *testing.T) {
	stub := &recoveryStub{err: errors.New("권한 오류")}
	h := &MySQLRecoveryHandler{runner: stub}
	result, err := h.Handle(context.Background(), port.Task{TaskType: "MYSQL_RECOVERY_VERIFY", ParametersJSON: `{"action":"verify"}`, ExecutionAttempt: 2})
	if err != nil || stub.calls != 1 || !strings.Contains(result, "권한 오류") {
		t.Fatalf("lost result: %s %v", result, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := h.Handle(ctx, port.Task{TaskType: "MYSQL_RECOVERY_VERIFY", ParametersJSON: `{"action":"verify"}`, ExecutionAttempt: 1}); !errors.Is(err, context.Canceled) {
		t.Fatal("lease cancellation ignored")
	}
}
