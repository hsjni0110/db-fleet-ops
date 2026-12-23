package application

import (
	"context"
	"crypto/sha256"
	"db-fleetops-agent/internal/port"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// ManagedOperationExecutor는 명령 시작과 결과를 영속화한다. 종료 불명 실행은 재실행하지 않는다.
type ManagedOperationExecutor struct {
	Directory string
	Next      TaskDispatcher
	Runtime   port.InstanceRuntime
	HostID    string
	Reconcile func(context.Context, port.Task) (string, bool)
}
type commandRecord struct {
	TaskType            string
	ReconcileParameters string
	TaskID              int64
	Attempt             int
	Fingerprint         string
	State               string
	Result              string
	ReportID            string
	Acknowledged        bool
	CandidateID         string
	InspectionState     string
	ErrorCode           string
}

var ErrExecutionUnknown = errors.New("실제 실행 종료 미확인 · 자원과 실행 기록 확인 필요")

func (e *ManagedOperationExecutor) Dispatch(ctx context.Context, t port.Task) (string, error) {
	if t.TaskType == "COLLECT_LINUX_STATUS" {
		return e.Next.Dispatch(ctx, t)
	}
	if e.Directory == "" {
		return "", errors.New("실행 기록 경로가 없습니다")
	}
	if err := os.MkdirAll(e.Directory, 0700); err != nil {
		return "", err
	}
	lock, err := os.OpenFile(filepath.Join(e.Directory, "executor.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return "", err
	}
	defer lock.Close()
	if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return "", ErrExecutionUnknown
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	// 인증 정보는 원장에 넣지 않고 명령의 의미만 해시로 고정한다.
	var parameters map[string]any
	if err = json.Unmarshal([]byte(t.ParametersJSON), &parameters); err != nil {
		return "", err
	}
	if parameters == nil {
		return "", errors.New("Task 입력은 JSON 객체여야 합니다")
	}
	delete(parameters, "password")
	delete(parameters, "username")
	delete(parameters, "servicePassword")
	delete(parameters, "serviceUsername")
	payload, err := json.Marshal(parameters)
	if err != nil {
		return "", err
	}
	digest := sha256.Sum256(append([]byte(t.TaskType+":"), payload...))
	fingerprint := hex.EncodeToString(digest[:])
	path := filepath.Join(e.Directory, strconv.FormatInt(t.TaskID, 10)+".json")
	var record commandRecord
	bytes, err := os.ReadFile(path)
	if err == nil {
		if json.Unmarshal(bytes, &record) != nil {
			return "", ErrExecutionUnknown
		}
		if record.Fingerprint != fingerprint || record.Attempt != t.ExecutionAttempt {
			return "", ErrExecutionUnknown
		}
		if record.State != "COMPLETED" {
			return "", ErrExecutionUnknown
		}
		return record.Result, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	reportID, err := newResultReportID()
	if err != nil {
		return "", err
	}
	candidate, _ := parameters["candidateId"].(string)
	record = commandRecord{CandidateID: candidate, TaskID: t.TaskID, Attempt: t.ExecutionAttempt, Fingerprint: fingerprint, State: "STARTED", ReportID: reportID}
	if t.TaskType == "MYSQL_ARTIFACT_DELETE" || t.TaskType == "MYSQL_TRANSITION" {
		record.TaskType = t.TaskType
		record.ReconcileParameters = string(payload)
	}
	if err = writeCommand(path, record); err != nil {
		return "", err
	}
	result, dispatchErr := e.Next.Dispatch(ctx, t)
	if dispatchErr != nil {
		// 오류 문자열 대신 안전한 코드만 저장하고 예약은 유지한다.
		record.State = "FAILED"
		record.ErrorCode = "TASK_EXECUTION_UNKNOWN"
		if errors.Is(dispatchErr, port.ErrNoSideEffect) {
			record.ErrorCode = "TASK_EXECUTION_REJECTED"
		}
		if err = writeCommand(path, record); err != nil {
			return "", ErrExecutionUnknown
		}
		return "", ErrExecutionUnknown
	}
	record.State = "COMPLETED"
	var original map[string]any
	json.Unmarshal([]byte(t.ParametersJSON), &original)
	for _, key := range []string{"password", "servicePassword"} {
		secret, ok := original[key].(string)
		if !ok || secret == "" {
			continue
		}
		var payload any
		if json.Unmarshal([]byte(result), &payload) != nil {
			return "", ErrExecutionUnknown
		}
		sanitized, encodeErr := json.Marshal(redactResult(payload, secret))
		if encodeErr != nil {
			return "", ErrExecutionUnknown
		}
		result = string(sanitized)
	}

	record.Result = result
	if err = writeCommand(path, record); err != nil {
		return "", ErrExecutionUnknown
	}
	return result, nil
}

// Flush는 결과를 재전송할 뿐 작업을 다시 실행하지 않는다. 충돌이면 원장을 보존한다.
func (e *ManagedOperationExecutor) Flush(ctx context.Context, p port.TaskPort) error {
	if err := os.MkdirAll(e.Directory, 0700); err != nil {
		return err
	}
	lock, err := os.OpenFile(filepath.Join(e.Directory, "executor.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return ErrExecutionUnknown
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	files, err := filepath.Glob(filepath.Join(e.Directory, "*.json"))
	if err != nil {
		return err
	}
	for _, path := range files {
		bytes, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		var r commandRecord
		if err = json.Unmarshal(bytes, &r); err != nil {
			return err
		}
		if r.Acknowledged {
			continue
		}
		if r.State != "COMPLETED" && (r.TaskType == "MYSQL_ARTIFACT_DELETE" || r.TaskType == "MYSQL_TRANSITION") && e.Reconcile != nil {
			if result, ok := e.Reconcile(ctx, port.Task{TaskID: r.TaskID, TaskType: r.TaskType, ParametersJSON: r.ReconcileParameters, ExecutionAttempt: r.Attempt}); ok {
				r.State = "COMPLETED"
				r.Result = result
				if err = writeCommand(path, r); err != nil {
					return err
				}
			}
		}
		if r.State != "COMPLETED" && r.State != "FAILED" {
			if e.Runtime != nil && r.CandidateID != "" {
				inspectionCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
				actual, inspectErr := e.Runtime.Inspect(inspectionCtx, port.InstanceRef{HostID: e.HostID, InstanceID: r.CandidateID, RuntimeID: "fleetops-recovery-" + r.CandidateID})
				cancel()
				r.InspectionState = "UNKNOWN"
				if inspectErr == nil {
					r.InspectionState = actual.State
				}
				if err = writeCommand(path, r); err != nil {
					return err
				}
			}
			// 컨테이너 생존은 SQL 적용 완료의 증거가 아니므로 자동 재생하지 않는다.
			return ErrExecutionUnknown
		}
		if r.State == "FAILED" {
			err = p.FailTask(ctx, r.TaskID, r.Attempt, r.ReportID, r.ErrorCode, "실행 실패 · 외부 작업과 예약 확인 필요")
		} else {
			err = p.CompleteTask(ctx, r.TaskID, r.Attempt, r.ReportID, r.Result)
		}
		if err != nil {
			return err
		}
		r.Acknowledged = true
		if err = writeCommand(path, r); err != nil {
			return err
		}
	}
	return nil
}

func writeCommand(path string, record commandRecord) error {
	bytes, err := json.Marshal(record)
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".command-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if err = file.Chmod(0600); err != nil {
		return err
	}
	if _, err = file.Write(bytes); err != nil {
		return err
	}
	if err = file.Sync(); err != nil {
		return err
	}
	if err = file.Close(); err != nil {
		return err
	}
	if err = os.Rename(file.Name(), path); err != nil {
		return err
	}
	dir, err := os.Open(filepath.Dir(path))
	if err != nil {
		return err
	}
	defer dir.Close()
	if err = dir.Sync(); err != nil {
		return fmt.Errorf("실행 원장 동기화 실패: %w", err)
	}
	return nil
}

// 구조화된 식별자는 실행 계약이므로 값의 부분 문자열로 수정하지 않는다.
// 비밀 필드는 제거하고, 사용자에게 표시하는 진단 문구에서만 비밀번호를 가린다.
func redactResult(value any, secret string) any {
	switch v := value.(type) {
	case []any:
		for i, item := range v {
			v[i] = redactResult(item, secret)
		}
	case map[string]any:
		for key, item := range v {
			switch strings.ToLower(key) {
			case "password", "servicepassword", "token", "secret":
				v[key] = "[REDACTED]"
			case "message", "errormessage", "cleanuperrormessage", "error", "reason", "detail":
				v[key] = redactDiagnostic(item, secret)
			default:
				v[key] = redactResult(item, secret)
			}
		}
	}
	return value
}

func redactDiagnostic(value any, secret string) any {
	switch v := value.(type) {
	case string:
		return strings.ReplaceAll(v, secret, "[REDACTED]")
	case []any:
		for i, item := range v {
			v[i] = redactDiagnostic(item, secret)
		}
	case map[string]any:
		for key, item := range v {
			v[key] = redactDiagnostic(item, secret)
		}
	}
	return value
}
