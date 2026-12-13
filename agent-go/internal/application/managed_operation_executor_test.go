package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

type durableEffect struct{ path string }

func (d durableEffect) Dispatch(ctx context.Context, task port.Task) (string, error) {
	f, e := os.OpenFile(d.path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0600)
	if e != nil {
		return "", e
	}
	defer f.Close()
	_, e = f.WriteString("effect\n")
	return `{"status":"DONE"}`, e
}
func TestLostReplyDoesNotRepeatSideEffect(t *testing.T) {
	dir := t.TempDir()
	effect := filepath.Join(dir, "effects")
	task := port.Task{TaskID: 71, ExecutionAttempt: 1, TaskType: "MYSQL_RECOVERY_REPLAY", ParametersJSON: `{"candidate":"a","password":"secret"}`}
	first := &ManagedOperationExecutor{Directory: filepath.Join(dir, "journal"), Next: durableEffect{effect}}
	result, err := first.Dispatch(context.Background(), task)
	if err != nil {
		t.Fatal(err)
	}
	restarted := &ManagedOperationExecutor{Directory: filepath.Join(dir, "journal"), Next: durableEffect{effect}}
	again, err := restarted.Dispatch(context.Background(), task)
	if err != nil || again != result {
		t.Fatalf("%s %v", again, err)
	}
	bytes, _ := os.ReadFile(effect)
	if string(bytes) != "effect\n" {
		t.Fatalf("부작용 중복: %s", bytes)
	}
	task.ParametersJSON = `{"candidate":"b"}`
	if _, err = restarted.Dispatch(context.Background(), task); err == nil {
		t.Fatal("같은 명령의 다른 입력 허용")
	}
}

type cancellableEffect struct{ started chan struct{} }

func (e cancellableEffect) Dispatch(ctx context.Context, task port.Task) (string, error) {
	close(e.started)
	return "", exec.CommandContext(ctx, "sleep", "30").Run()
}
func TestSafetyCancellationDoesNotBlockMonitoring(t *testing.T) {
	source := &monitorSource{}
	tasks := &fakeTaskPort{task: &port.Task{TaskID: 90, ExecutionAttempt: 1, TaskType: "MYSQL_LOGICAL_BACKUP", ParametersJSON: `{}`}, renewError: port.ErrTaskExecutionConflict}
	started := make(chan struct{})
	executor := &ManagedOperationExecutor{Directory: t.TempDir(), Next: cancellableEffect{started}}
	service := NewAgentService(nil, &fakeHeartbeatPort{}, tasks, &fakeLinuxInfoPort{}, executor, nil, nil)
	service.Monitor = &InstanceMonitor{Source: source, Probe: monitorProbe{}, Interval: 10 * time.Millisecond, Timeout: time.Second}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- service.Run(ctx, time.Second, 20*time.Millisecond, 30*time.Millisecond, time.Second) }()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("백업 시작 실패")
	}
	time.Sleep(100 * time.Millisecond)
	before := source.reports.Load()
	time.Sleep(50 * time.Millisecond)
	if source.reports.Load() <= before {
		t.Fatal("취소 후 관측 정지")
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("종료 실패")
	}
	if _, err := executor.Dispatch(context.Background(), *tasks.task); !errors.Is(err, ErrExecutionUnknown) {
		t.Fatalf("취소 불명 실행 재시도: %v", err)
	}
	t.Logf("취소 후 관측 계속, observations=%d, 재실행 차단", source.reports.Load())
}
