package task

import (
	"context"
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
	"time"

	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/infra/restore"
	"db-fleetops-agent/internal/port"
)

// TaskTypeMySQLRestoreVerify는 통신 규약에서 임시 복원 및 검증 작업을 식별합니다.
const TaskTypeMySQLRestoreVerify = "MYSQL_RESTORE_VERIFY"

// MySQLRestoreVerifyRequest는 임시 복원, 검증 정책, 정리를 지정하는 작업 요청 데이터입니다.
type MySQLRestoreVerifyRequest struct {
	Isolated                       bool                   `json:"isolated"`
	CandidateID                    string                 `json:"candidateId"`
	ServerVersion                  string                 `json:"serverVersion"`
	OperationJobID                 int64                  `json:"operationJobId"`
	DatabaseID                     int64                  `json:"databaseId"`
	BackupTaskID                   int64                  `json:"backupTaskId"`
	SourceDatabaseName             string                 `json:"sourceDatabaseName"`
	BackupFile                     string                 `json:"backupFile"`
	ExpectedChecksumSHA256         string                 `json:"expectedChecksumSha256"`
	Host                           string                 `json:"host"`
	Port                           int                    `json:"port"`
	Username                       string                 `json:"username"`
	Password                       string                 `json:"password"`
	TemporaryDatabaseName          string                 `json:"temporaryDatabaseName"`
	ExpectedTables                 []string               `json:"expectedTables"`
	VerifyRowCount                 bool                   `json:"verifyRowCount"`
	Cleanup                        bool                   `json:"cleanup"`
	BusinessVerificationProfileKey string                 `json:"businessVerificationProfileKey"`
	BusinessRules                  []restore.BusinessRule `json:"businessRules"`
}

// MySQLRestoreVerifyResult는 기술 검증, 업무 검증, 정리 결과를 구분하는 작업 결과입니다.
type MySQLRestoreVerifyResult struct {
	Status                string                                 `json:"status"`
	OperationJobID        int64                                  `json:"operationJobId"`
	DatabaseID            int64                                  `json:"databaseId"`
	BackupTaskID          int64                                  `json:"backupTaskId"`
	SourceDatabaseName    string                                 `json:"sourceDatabaseName"`
	BackupFile            string                                 `json:"backupFile"`
	TemporaryDatabaseName string                                 `json:"temporaryDatabaseName"`
	RestoredTableCount    int                                    `json:"restoredTableCount"`
	CheckedTableCount     int                                    `json:"checkedTableCount"`
	TotalRowCount         int64                                  `json:"totalRowCount"`
	StartedAt             string                                 `json:"startedAt"`
	CompletedAt           string                                 `json:"completedAt"`
	Items                 []restore.MySQLRestoreVerifyItemResult `json:"items"`
	Message               string                                 `json:"message"`
	ErrorCode             string                                 `json:"errorCode,omitempty"`
	ErrorMessage          string                                 `json:"errorMessage,omitempty"`
	TechnicalStatus       string                                 `json:"technicalStatus"`
	BusinessVerification  restore.MySQLBusinessVerifyResult      `json:"businessVerification"`
	CleanupStatus         string                                 `json:"cleanupStatus"`
	CleanupErrorCode      string                                 `json:"cleanupErrorCode,omitempty"`
	CleanupErrorMessage   string                                 `json:"cleanupErrorMessage,omitempty"`
}

// MySQLRestoreRunner는 백업을 가져오고 요청에 따라 임시 스키마를 삭제합니다.
type MySQLRestoreRunner interface {
	Run(context.Context, restore.MySQLRestoreRequest) (restore.MySQLRestoreResult, error)
	Cleanup(context.Context, restore.MySQLRestoreCleanupRequest) error
}

// MySQLRestoreVerifier는 복원된 테이블을 검사하고 기술 검증 근거를 반환합니다.
type MySQLRestoreVerifier interface {
	Verify(context.Context, restore.MySQLRestoreVerifyRequest) (restore.MySQLRestoreVerifyResult, error)
}

// MySQLBusinessVerifier는 업무 규칙을 평가하며, 실패를 반환 결과에 포함합니다.
type MySQLBusinessVerifier interface {
	Verify(context.Context, restore.MySQLBusinessVerifyRequest) restore.MySQLBusinessVerifyResult
}

// MySQLRestoreVerifyHandler는 임시 복원, 기술 및 업무 검증, 선택적인 정리를 조정합니다.
type MySQLRestoreVerifyHandler struct {
	isolated         *recovery.Runner
	runner           MySQLRestoreRunner
	verifier         MySQLRestoreVerifier
	businessVerifier MySQLBusinessVerifier
}

// NewMySQLRestoreVerifyHandler는 로컬 MySQL 명령과 SQL 기반 검증기를 사용하는 핸들러를 생성합니다.
func NewMySQLRestoreVerifyHandler() *MySQLRestoreVerifyHandler {
	return NewMySQLRestoreVerifyHandlerWithAllDependencies(restore.NewMySQLRestoreRunner(),
		restore.NewMySQLRestoreVerifier(), restore.NewMySQLBusinessVerifier())
}

// NewMySQLRestoreVerifyHandlerWithDependencies는 복원과 기술 검증 의존성을 주입하고 기본 업무 검증기를 사용합니다.
func NewMySQLRestoreVerifyHandlerWithDependencies(runner MySQLRestoreRunner,
	verifier MySQLRestoreVerifier) *MySQLRestoreVerifyHandler {
	return NewMySQLRestoreVerifyHandlerWithAllDependencies(runner, verifier,
		restore.NewMySQLBusinessVerifier())
}

// NewMySQLRestoreVerifyHandlerWithAllDependencies는 복원, 기술 검증, 업무 검증 어댑터를 주입합니다.
func NewMySQLRestoreVerifyHandlerWithAllDependencies(runner MySQLRestoreRunner,
	verifier MySQLRestoreVerifier, businessVerifier MySQLBusinessVerifier) *MySQLRestoreVerifyHandler {
	return &MySQLRestoreVerifyHandler{runner: runner, verifier: verifier,
		businessVerifier: businessVerifier}
}

// Supports는 해당 작업이 임시 복원 검증을 요청하는지 반환합니다.
func (h *MySQLRestoreVerifyHandler) Supports(taskType string) bool {
	return taskType == TaskTypeMySQLRestoreVerify
}

// Handle은 작업을 검증하고 복원, 검증, 요청된 정리를 수행합니다.
// 작업 수행 중 발생한 실패는 JSON 결과에 포함하며, 디코딩과 입력 검증 실패는 오류로 반환합니다.
func (h *MySQLRestoreVerifyHandler) Handle(ctx context.Context, task port.Task) (string, error) {
	startedAt := time.Now()
	var request MySQLRestoreVerifyRequest
	if err := json.Unmarshal([]byte(task.ParametersJSON), &request); err != nil {
		return "", err
	}
	if request.Isolated {
		return h.handleIsolated(ctx, task, request)
	}
	if err := validateMySQLRestoreVerifyTaskRequest(request); err != nil {
		return "", err
	}

	temporaryDatabaseName := request.TemporaryDatabaseName
	if temporaryDatabaseName == "" {
		temporaryDatabaseName = buildTemporaryDatabaseName(request.SourceDatabaseName,
			request.OperationJobID, startedAt)
	}

	restoreResult, restoreErr := h.runner.Run(ctx, restore.MySQLRestoreRequest{
		Host: request.Host, Port: request.Port, Username: request.Username,
		Password: request.Password, BackupFile: request.BackupFile,
		ExpectedChecksumSHA256: request.ExpectedChecksumSHA256,
		TemporaryDatabaseName:  temporaryDatabaseName, Cleanup: false,
	})

	verifyResult := restore.MySQLRestoreVerifyResult{}
	technicalStatus := "FAILED"
	if restoreErr == nil {
		var verifyErr error
		verifyResult, verifyErr = h.verifier.Verify(ctx, restore.MySQLRestoreVerifyRequest{
			Host: request.Host, Port: request.Port, Username: request.Username,
			Password: request.Password, TemporaryDatabaseName: temporaryDatabaseName,
			ExpectedTables: request.ExpectedTables, VerifyRowCount: request.VerifyRowCount,
		})
		if verifyErr == nil && strings.EqualFold(verifyResult.Status, "VERIFIED") {
			technicalStatus = "VERIFIED"
		}
	}

	businessResult := restore.MySQLBusinessVerifyResult{Status: "NOT_APPLIED",
		RuleResults: []restore.BusinessRuleResult{}}
	if request.BusinessVerificationProfileKey != "" {
		if technicalStatus == "VERIFIED" {
			businessResult = h.businessVerifier.Verify(ctx, restore.MySQLBusinessVerifyRequest{
				Host: request.Host, Port: request.Port, Username: request.Username,
				Password: request.Password, TemporaryDatabaseName: temporaryDatabaseName,
				ProfileKey: request.BusinessVerificationProfileKey, Rules: request.BusinessRules,
			})
		} else {
			businessResult = restore.MySQLBusinessVerifyResult{
				ProfileKey: request.BusinessVerificationProfileKey, Status: "SKIPPED",
				RuleResults: []restore.BusinessRuleResult{}}
		}
	}

	var cleanupErr error
	cleanupStatus := "NOT_REQUESTED"
	if request.Cleanup && (!restoreResult.Created || restoreResult.ErrorCode == restore.BackupIntegrityCheckFailed) {
		cleanupStatus = "SKIPPED"
	} else if request.Cleanup {
		cleanupErr = cleanupTemporaryDatabase(ctx, h.runner, request, temporaryDatabaseName, restoreResult.ServerUUID)
		cleanupStatus = "COMPLETED"
		if cleanupErr != nil {
			cleanupStatus = "FAILED"
		}
	}

	status, errorCode, errorMessage := decideRestoreVerificationStatus(technicalStatus,
		businessResult.Status, cleanupStatus, restoreResult, verifyResult, restoreErr, cleanupErr)
	result := MySQLRestoreVerifyResult{
		Status: status, OperationJobID: request.OperationJobID, DatabaseID: request.DatabaseID,
		BackupTaskID: request.BackupTaskID, SourceDatabaseName: request.SourceDatabaseName,
		BackupFile: request.BackupFile, TemporaryDatabaseName: temporaryDatabaseName,
		RestoredTableCount: verifyResult.RestoredTableCount,
		CheckedTableCount:  verifyResult.CheckedTableCount, TotalRowCount: verifyResult.TotalRowCount,
		StartedAt: startedAt.Format(time.RFC3339), CompletedAt: time.Now().Format(time.RFC3339),
		Items: verifyResult.Items, Message: "restore verification completed",
		ErrorCode: errorCode, ErrorMessage: errorMessage, TechnicalStatus: technicalStatus,
		BusinessVerification: businessResult, CleanupStatus: cleanupStatus,
	}
	if cleanupErr != nil {
		result.CleanupErrorCode = "CLEANUP_FAILED"
		result.CleanupErrorMessage = cleanupErr.Error()
	}
	resultBytes, err := json.Marshal(result)
	if err != nil {
		return "", err
	}
	return string(resultBytes), nil
}

func decideRestoreVerificationStatus(technicalStatus, businessStatus, cleanupStatus string,
	restoreResult restore.MySQLRestoreResult, verifyResult restore.MySQLRestoreVerifyResult,
	restoreErr, cleanupErr error) (string, string, string) {
	if technicalStatus == "FAILED" {
		code, message := verifyResult.ErrorCode, verifyResult.ErrorMessage
		if restoreErr != nil {
			code, message = restoreResult.ErrorCode, restoreResult.ErrorMessage
		}
		if code == "" {
			code = "RESTORE_VERIFY_FAILED"
		}
		if message == "" {
			message = "technical verification failed"
		}
		return "FAILED", code, message
	}
	if businessStatus == "ERROR" {
		return "FAILED", "BUSINESS_VERIFICATION_ERROR", "one or more Business Rules could not be evaluated"
	}
	if businessStatus == "FAILED" {
		return "FAILED", "BUSINESS_VERIFICATION_FAILED", "one or more Business Rules found violations"
	}
	if cleanupStatus == "FAILED" {
		return "CLEANUP_FAILED", "CLEANUP_FAILED", cleanupErr.Error()
	}
	return "VERIFIED", "", ""
}

func cleanupTemporaryDatabase(ctx context.Context, runner MySQLRestoreRunner,
	request MySQLRestoreVerifyRequest, temporaryDatabaseName, serverUUID string) error {
	return runner.Cleanup(ctx, restore.MySQLRestoreCleanupRequest{
		Host: request.Host, Port: request.Port, Username: request.Username,
		Password: request.Password, BackupFile: request.BackupFile,
		TemporaryDatabaseName: temporaryDatabaseName, ServerUUID: serverUUID,
	})
}

func validateMySQLRestoreVerifyTaskRequest(request MySQLRestoreVerifyRequest) error {
	if request.OperationJobID <= 0 {
		return fmt.Errorf("operationJobId is required")
	}
	if request.DatabaseID <= 0 {
		return fmt.Errorf("databaseId is required")
	}
	if request.BackupTaskID <= 0 {
		return fmt.Errorf("backupTaskId is required")
	}
	if request.SourceDatabaseName == "" {
		return fmt.Errorf("sourceDatabaseName is required")
	}
	if request.BackupFile == "" {
		return fmt.Errorf("backupFile is required")
	}
	if request.Host == "" {
		return fmt.Errorf("host is required")
	}
	if request.Port <= 0 {
		return fmt.Errorf("port is required")
	}
	if request.Username == "" {
		return fmt.Errorf("username is required")
	}
	if request.TemporaryDatabaseName != "" && !isSafeRestoreVerifyDatabaseName(request.TemporaryDatabaseName) {
		return fmt.Errorf("temporaryDatabaseName contains unsafe characters: %s", request.TemporaryDatabaseName)
	}
	return nil
}

func buildTemporaryDatabaseName(sourceDatabaseName string, operationJobID int64, now time.Time) string {
	return fmt.Sprintf("restore_verify_%s_%d_%s", sanitizeRestoreVerifyName(sourceDatabaseName),
		operationJobID, now.Format("20060102_150405"))
}

func sanitizeRestoreVerifyName(value string) string {
	var builder strings.Builder
	for _, r := range value {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') ||
			(r >= '0' && r <= '9') || r == '_' {
			builder.WriteRune(r)
		} else {
			builder.WriteRune('_')
		}
	}
	if builder.Len() == 0 {
		return "database"
	}
	return builder.String()
}

func isSafeRestoreVerifyDatabaseName(value string) bool {
	matched, err := regexp.MatchString(`^[a-zA-Z0-9_]+$`, value)
	return value != "" && err == nil && matched
}

func (h *MySQLRestoreVerifyHandler) ConfigureIsolation(directory string, runtime port.InstanceRuntime, hostID string) {
	h.isolated = &recovery.Runner{BackupDirectory: directory, Runtime: runtime, HostID: hostID}
}
func (h *MySQLRestoreVerifyHandler) handleIsolated(ctx context.Context, task port.Task, request MySQLRestoreVerifyRequest) (string, error) {
	if h.isolated == nil || task.ExecutionAttempt != 1 || request.CandidateID == "" {
		return "", fmt.Errorf("격리 검증 실행 근거 필요")
	}
	rules := make([]recovery.Rule, 0, len(request.BusinessRules))
	for _, rule := range request.BusinessRules {
		rules = append(rules, recovery.Rule{Code: rule.Code, Name: rule.Name, Query: rule.Query, TimeoutMillis: rule.TimeoutMillis})
	}
	tables := map[string]int64{}
	for _, table := range request.ExpectedTables {
		tables[table] = 0
	}
	checked, err := h.isolated.VerifyDump(ctx, recovery.Request{Schema: request.SourceDatabaseName, CandidateID: request.CandidateID, Backup: recovery.Backup{File: request.BackupFile, Checksum: request.ExpectedChecksumSHA256, ServerVersion: request.ServerVersion, Tables: tables, Rules: rules}})
	status, technical, cleanup := "VERIFIED", "VERIFIED", "COMPLETED"
	message := "격리 백업 검증 완료"
	failed := 0
	for _, rule := range checked.RuleResults {
		if rule["status"] != "VERIFIED" {
			failed++
		}
	}
	business := "NOT_APPLIED"
	if len(rules) > 0 {
		business = "VERIFIED"
	}
	if failed > 0 {
		business = "FAILED"
		status = "FAILED"
	}
	if err != nil {
		status = "FAILED"
		technical = "FAILED"
		cleanup = "FAILED"
		message = "격리 검증 미완료 · 작업 자원 확인 필요"
	}
	items := []map[string]any{}
	var total int64
	for table, count := range checked.Tables {
		items = append(items, map[string]any{"tableName": table, "existsInRestoredDb": true, "rowCount": count, "status": "VERIFIED", "message": "격리 복원 테이블 검사"})
		total += count
	}
	result := map[string]any{"status": status, "operationJobId": request.OperationJobID, "databaseId": request.DatabaseID, "backupTaskId": request.BackupTaskID, "sourceDatabaseName": request.SourceDatabaseName, "backupFile": request.BackupFile, "temporaryDatabaseName": request.SourceDatabaseName,
		"restoredTableCount": len(items), "checkedTableCount": len(items), "totalRowCount": total, "items": items, "message": message, "technicalStatus": technical, "cleanupStatus": cleanup, "resource": checked.Resource,
		"businessVerification": map[string]any{"profileKey": request.BusinessVerificationProfileKey, "status": business, "checkedRuleCount": len(rules), "failedRuleCount": failed, "ruleResults": checked.RuleResults}}
	encoded, encodeErr := json.Marshal(result)
	return string(encoded), encodeErr
}
