package task

import (
	"context"
	"encoding/json"

	"db-fleetops-agent/internal/infra/backup"
	"db-fleetops-agent/internal/port"
)

// TaskTypeMySQLLogicalBackup은 통신 규약에서 MySQL 논리 백업 작업을 식별합니다.
const TaskTypeMySQLLogicalBackup = "MYSQL_LOGICAL_BACKUP"

// MySQLBackupRequest는 원본 연결 정보와 백업 옵션을 담은 논리 백업 작업 요청 데이터입니다.
type MySQLBackupRequest struct {
	Protection         bool   `json:"protection"`
	ExpectedServerUUID string `json:"expectedServerUuid"`
	DatabaseName       string `json:"databaseName"`
	Host               string `json:"host"`
	Port               int    `json:"port"`
	Username           string `json:"username"`
	Password           string `json:"password"`
	BackupType         string `json:"backupType"`
	Compression        bool   `json:"compression"`
}

// MySQLBackupRunner는 덤프 파일을 생성하고 검증 메타데이터 또는 오류를 반환합니다.
type MySQLBackupRunner interface {
	Run(
		ctx context.Context,
		request backup.MySQLDumpRequest,
	) (backup.MySQLDumpResult, error)
}

// MySQLBackupHandler는 논리 백업 작업을 디코딩하고 백업 실행기를 통해 파일을 저장합니다.
type MySQLBackupHandler struct {
	backupDirectory string
	runner          MySQLBackupRunner
}

// NewMySQLBackupHandler는 논리 백업의 저장 디렉터리와 선택적인 binlog 좌표 수집을 설정합니다.
func NewMySQLBackupHandler(
	backupDirectory string,
	captureBinlogPosition bool,
) *MySQLBackupHandler {
	return &MySQLBackupHandler{
		backupDirectory: backupDirectory,
		runner:          backup.NewMySQLDumpRunner(captureBinlogPosition),
	}
}

// NewMySQLBackupHandlerWithRunner는 작업 디코딩과 결과 직렬화를 유지하면서 백업 실행 의존성을 주입합니다.
func NewMySQLBackupHandlerWithRunner(
	backupDirectory string,
	runner MySQLBackupRunner,
) *MySQLBackupHandler {
	return &MySQLBackupHandler{
		backupDirectory: backupDirectory,
		runner:          runner,
	}
}

// Supports는 해당 작업이 MySQL 논리 백업을 요청하는지 반환합니다.
func (h *MySQLBackupHandler) Supports(
	taskType string,
) bool {
	return taskType == TaskTypeMySQLLogicalBackup
}

// Handle은 백업 요청을 디코딩하고 백업을 실행한 뒤 결과를 직렬화하며, 실패 시 오류를 반환합니다.
func (h *MySQLBackupHandler) Handle(
	ctx context.Context,
	task port.Task,
) (string, error) {
	var request MySQLBackupRequest

	if err := json.Unmarshal(
		[]byte(task.ParametersJSON),
		&request,
	); err != nil {
		return "", err
	}

	result, err :=
		h.runner.Run(
			ctx,
			backup.MySQLDumpRequest{
				Protection:         request.Protection,
				ExpectedServerUUID: request.ExpectedServerUUID,
				Host:               request.Host,
				Port:               request.Port,
				Username:           request.Username,
				Password:           request.Password,
				DatabaseName:       request.DatabaseName,
				BackupDirectory:    h.backupDirectory,
				Compression:        request.Compression,
			},
		)

	if err != nil {
		return "", err
	}

	result.Scope = "SCHEMA"
	resultBytes, err :=
		json.Marshal(result)

	if err != nil {
		return "", err
	}

	return string(resultBytes), nil
}
