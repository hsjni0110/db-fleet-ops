package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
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

func TestNullCredentialParametersAreRejected(t *testing.T) {
	task := port.Task{ParametersJSON: "null"}
	if err := addCredentialToParameters(&task, port.TaskCredential{Password: "secret"}); err == nil {
		t.Fatal("null 입력 허용")
	}
}

type rejectedEffect struct{}

func (rejectedEffect) Dispatch(context.Context, port.Task) (string, error) {
	return "", errors.New("password=secret")
}
func TestFailedResultIsReportedWithoutSecretOrRepeat(t *testing.T) {
	dir := t.TempDir()
	executor := &ManagedOperationExecutor{Directory: dir, Next: rejectedEffect{}}
	task := port.Task{TaskID: 72, ExecutionAttempt: 1, TaskType: "MYSQL_LOGICAL_BACKUP", ParametersJSON: `{"password":"secret"}`}
	executor.Dispatch(context.Background(), task)
	sink := &fakeTaskPort{}
	if err := executor.Flush(context.Background(), sink); err != nil {
		t.Fatal(err)
	}
	if !sink.failCalled {
		t.Fatal("실패 보고 없음")
	}
	data, _ := os.ReadFile(filepath.Join(dir, "72.json"))
	if strings.Contains(string(data), "secret") {
		t.Fatal("비밀번호 기록")
	}
}

type secretResult struct{}

func (secretResult) Dispatch(context.Context, port.Task) (string, error) {
	return `{"errorMessage":"failed: a\"b"}`, nil
}
func TestResultJournalRedactsEscapedSecret(t *testing.T) {
	dir := t.TempDir()
	executor := &ManagedOperationExecutor{Directory: dir, Next: secretResult{}}
	result, err := executor.Dispatch(context.Background(), port.Task{TaskID: 73, ExecutionAttempt: 1, TaskType: "test", ParametersJSON: `{"password":"a\"b"}`})
	if err != nil {
		t.Fatal(err)
	}
	var payload map[string]string
	if err = json.Unmarshal([]byte(result), &payload); err != nil {
		t.Fatal(err)
	}
	if payload["errorMessage"] != "failed: [REDACTED]" {
		t.Fatalf("비밀값 제거 실패: %s", result)
	}
}

func TestFlushCannotOverwriteAnotherExecutorJournal(t *testing.T) {
	dir := t.TempDir()
	lock, err := os.OpenFile(filepath.Join(dir, "executor.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		t.Fatal(err)
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	executor := &ManagedOperationExecutor{Directory: dir}
	if err = executor.Flush(context.Background(), &fakeTaskPort{}); !errors.Is(err, ErrExecutionUnknown) {
		t.Fatalf("실행기 잠금 무시: %v", err)
	}
}

func TestProvisioningServiceSecretIsNotWrittenToJournal(t *testing.T) {
	executor := &ManagedOperationExecutor{Directory: t.TempDir(), Next: secretResult{}}
	result, err := executor.Dispatch(context.Background(), port.Task{TaskID: 91, ExecutionAttempt: 1, TaskType: "MYSQL_INSTANCE_PROVISION", ParametersJSON: `{"password":"internal","servicePassword":"a\"b"}`})
	if err != nil {
		t.Fatal(err)
	}
	var payload map[string]string
	json.Unmarshal([]byte(result), &payload)
	if payload["errorMessage"] != "failed: [REDACTED]" {
		t.Fatal("서비스 계정 비밀번호가 실행 원장에 남음")
	}
}

func TestDeletedFilesAreReconciledWithoutRepeatingDispatch(t *testing.T) {
	dir := t.TempDir()
	record := commandRecord{TaskID: 91, Attempt: 1, TaskType: "MYSQL_ARTIFACT_DELETE", ReconcileParameters: `{"artifactId":4}`, State: "STARTED", ReportID: "retirement-report"}
	if err := writeCommand(filepath.Join(dir, "91.json"), record); err != nil {
		t.Fatal(err)
	}
	executor := ManagedOperationExecutor{Directory: dir, Next: durableEffect{filepath.Join(dir, "should-not-run")}, Reconcile: func(ctx context.Context, t port.Task) (string, bool) {
		return `{"artifactId":4,"state":"DELETED"}`, true
	}}
	p := &fakeTaskPort{}
	if err := executor.Flush(context.Background(), p); err != nil {
		t.Fatal(err)
	}
	if !p.completeCalled || p.failCalled || p.resultReportID != "retirement-report" {
		t.Fatal("정리 대조 결과 보고 실패")
	}
	if _, err := os.Stat(filepath.Join(dir, "should-not-run")); !os.IsNotExist(err) {
		t.Fatal("정리 명령 재실행")
	}
}

func TestInterruptedTransitionIsInspectedWithoutDispatch(t *testing.T) {
	dir := t.TempDir()
	record := commandRecord{TaskID: 92, Attempt: 1, TaskType: "MYSQL_TRANSITION", ReconcileParameters: `{"transitionId":"approved-transition"}`, State: "STARTED", ReportID: "transition-report"}
	if err := writeCommand(filepath.Join(dir, "92.json"), record); err != nil {
		t.Fatal(err)
	}
	executor := ManagedOperationExecutor{Directory: dir, Next: durableEffect{filepath.Join(dir, "must-not-run")}, Reconcile: func(ctx context.Context, task port.Task) (string, bool) {
		return `{"transitionId":"approved-transition","verified":false,"mutationStarted":true,"reason":"실제 상태 점검 필요"}`, true
	}}
	p := &fakeTaskPort{}
	if err := executor.Flush(context.Background(), p); err != nil {
		t.Fatal(err)
	}
	if !p.completeCalled || p.failCalled || p.resultReportID != "transition-report" {
		t.Fatal("전환의 실제 대조 결과를 보고하지 않음")
	}
	if _, err := os.Stat(filepath.Join(dir, "must-not-run")); !os.IsNotExist(err) {
		t.Fatal("미확정 전환 명령 재실행")
	}
}

// 비밀번호와 DB 이름이 같아도 실제 파일 경로가 바뀌면 후속 복원이 불가능하다.
func TestResultRedactionPreservesBackupArtifactReference(t *testing.T) {
	payload := map[string]any{
		"backupFile":   "/var/lib/db-fleet-agent/backups/test-123.sql",
		"schema":       "test",
		"backupSource": map[string]any{"file": "/var/lib/db-fleet-agent/backups/test-123.sql"},
		"message":      "failed for password test",
		"nested":       map[string]any{"password": "test", "detail": "test"},
	}
	result := redactResult(payload, "test").(map[string]any)
	if result["backupFile"] != "/var/lib/db-fleet-agent/backups/test-123.sql" {
		t.Fatal("후속 복원에 필요한 파일 식별자가 훼손됨")
	}
	if result["schema"] != "test" || result["backupSource"].(map[string]any)["file"] != "/var/lib/db-fleet-agent/backups/test-123.sql" {
		t.Fatal("복구 계획의 스키마·파일 식별자가 훼손됨")
	}
	if result["message"] != "failed for password [REDACTED]" {
		t.Fatal("오류 문구의 비밀번호가 제거되지 않음")
	}
	nested := result["nested"].(map[string]any)
	if nested["password"] != "[REDACTED]" || nested["detail"] != "[REDACTED]" {
		t.Fatal("중첩 비밀값이 제거되지 않음")
	}
}
