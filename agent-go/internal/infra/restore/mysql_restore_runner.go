package restore

import (
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"os"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

// BackupIntegrityCheckFailed는 백업 복원 전에 감지한 체크섬 불일치를 식별합니다.
const BackupIntegrityCheckFailed = "BACKUP_INTEGRITY_CHECK_FAILED"

// MySQLRestoreRequest는 덤프, 대상 연결, 임시 스키마와 선택적인 체크섬 검사 및 정리 설정을 지정합니다.
type MySQLRestoreRequest struct {
	Host                   string
	Port                   int
	Username               string
	Password               string
	BackupFile             string
	ExpectedChecksumSHA256 string
	TemporaryDatabaseName  string
	Cleanup                bool
}

// MySQLRestoreCleanupRequest는 삭제할 임시 스키마와 삭제에 사용할 연결 정보를 지정합니다.
type MySQLRestoreCleanupRequest struct {
	ServerUUID            string
	Host                  string
	Port                  int
	Username              string
	Password              string
	BackupFile            string
	TemporaryDatabaseName string
}

// MySQLRestoreResult는 복원 진행 상태와 복원 또는 정리 실패를 기록합니다.
type MySQLRestoreResult struct {
	ServerUUID            string `json:"serverUuid"`
	Created               bool   `json:"created"`
	Status                string `json:"status"`
	BackupFile            string `json:"backupFile"`
	TemporaryDatabaseName string `json:"temporaryDatabaseName"`
	StartedAt             string `json:"startedAt"`
	CompletedAt           string `json:"completedAt"`
	Message               string `json:"message"`
	ErrorCode             string `json:"errorCode,omitempty"`
	ErrorMessage          string `json:"errorMessage,omitempty"`
}

// CommandRunner는 전달받은 컨텍스트와 표준 스트림으로 프로세스를 실행하고 실행 오류를 반환합니다.
type CommandRunner interface {
	Run(
		ctx context.Context,
		name string,
		args []string,
		stdin io.Reader,
		stdout io.Writer,
		stderr io.Writer,
	) error
}

// ExecCommandRunner는 명령을 로컬 운영체제 프로세스로 실행합니다.
type ExecCommandRunner struct {
}

// Run은 전달받은 스트림으로 명령을 실행하고 컨텍스트가 취소되면 프로세스를 종료합니다.
func (r ExecCommandRunner) Run(
	ctx context.Context,
	name string,
	args []string,
	stdin io.Reader,
	stdout io.Writer,
	stderr io.Writer,
) error {
	command :=
		exec.CommandContext(
			ctx,
			name,
			args...,
		)

	command.Stdin = stdin
	command.Stdout = stdout
	command.Stderr = stderr

	return command.Run()
}

// MySQLRestoreRunner는 mysql 명령줄 클라이언트로 덤프를 임시 스키마에 가져옵니다.
type MySQLRestoreRunner struct {
	commandRunner CommandRunner
}

// NewMySQLRestoreRunner는 로컬 프로세스를 호출하는 복원 실행기를 생성합니다.
func NewMySQLRestoreRunner() *MySQLRestoreRunner {
	return &MySQLRestoreRunner{
		commandRunner: ExecCommandRunner{},
	}
}

// NewMySQLRestoreRunnerWithCommandRunner는 테스트나 대체 프로세스 어댑터를 위해 명령 실행 의존성을 주입합니다.
func NewMySQLRestoreRunnerWithCommandRunner(
	commandRunner CommandRunner,
) *MySQLRestoreRunner {
	return &MySQLRestoreRunner{
		commandRunner: commandRunner,
	}
}

// Run은 덤프와 선택적인 체크섬을 검증한 뒤 임시 스키마를 생성하고 덤프를 가져옵니다.
// 정리를 요청한 경우 가져오기 이후에 수행하며, 정리 실패는 결과 상태로 구분해 반환합니다.
func (r *MySQLRestoreRunner) Run(
	ctx context.Context,
	request MySQLRestoreRequest,
) (MySQLRestoreResult, error) {
	if err := validateMySQLRestoreRequest(request); err != nil {
		return MySQLRestoreResult{}, err
	}

	startedAt :=
		time.Now()

	backupFile, err := os.Open(request.BackupFile)
	if err != nil {
		return MySQLRestoreResult{}, err
	}
	defer backupFile.Close()

	if request.ExpectedChecksumSHA256 != "" {
		if err := verifyBackupChecksum(backupFile, request.ExpectedChecksumSHA256); err != nil {
			return MySQLRestoreResult{Status: "FAILED", ErrorCode: BackupIntegrityCheckFailed,
				ErrorMessage: err.Error()}, err
		}
	}

	defaultsFile, err :=
		createDefaultsFile(
			mysqlDefaultsFileRequest{
				Host:     request.Host,
				Port:     request.Port,
				Username: request.Username,
				Password: request.Password,
			},
		)

	if err != nil {
		return MySQLRestoreResult{}, err
	}

	defer os.Remove(defaultsFile)

	serverUUID, createErr := r.createTemporaryDatabase(
		ctx,
		defaultsFile,
		request.TemporaryDatabaseName,
	)
	if createErr != nil {
		return MySQLRestoreResult{}, fmt.Errorf(
			"failed to create temporary database: %w",
			createErr,
		)
	}

	restoreErr :=
		r.restoreBackupFile(
			ctx,
			defaultsFile,
			io.MultiReader(strings.NewReader(uuidGuardSQL(serverUUID)+";\n"), backupFile),
			request.TemporaryDatabaseName,
		)

	if restoreErr != nil {
		if request.Cleanup {
			_ = r.dropTemporaryDatabase(
				ctx,
				defaultsFile,
				request.TemporaryDatabaseName, serverUUID,
			)
		}

		return MySQLRestoreResult{Created: true, ServerUUID: serverUUID,
				Status:                "FAILED",
				BackupFile:            request.BackupFile,
				TemporaryDatabaseName: request.TemporaryDatabaseName,
				StartedAt:             startedAt.Format(time.RFC3339),
				CompletedAt:           time.Now().Format(time.RFC3339),
				ErrorCode:             "RESTORE_FAILED",
				ErrorMessage:          restoreErr.Error(),
			},
			restoreErr
	}

	if request.Cleanup {
		if err := r.dropTemporaryDatabase(
			ctx,
			defaultsFile,
			request.TemporaryDatabaseName, serverUUID,
		); err != nil {
			return MySQLRestoreResult{Created: true, ServerUUID: serverUUID,
					Status:                "CLEANUP_FAILED",
					BackupFile:            request.BackupFile,
					TemporaryDatabaseName: request.TemporaryDatabaseName,
					StartedAt:             startedAt.Format(time.RFC3339),
					CompletedAt:           time.Now().Format(time.RFC3339),
					Message:               "restore completed but cleanup failed",
					ErrorCode:             "CLEANUP_FAILED",
					ErrorMessage:          err.Error(),
				},
				err
		}
	}

	return MySQLRestoreResult{Created: true, ServerUUID: serverUUID,
		Status:                "RESTORED",
		BackupFile:            request.BackupFile,
		TemporaryDatabaseName: request.TemporaryDatabaseName,
		StartedAt:             startedAt.Format(time.RFC3339),
		CompletedAt:           time.Now().Format(time.RFC3339),
		Message:               "mysql backup restored to temporary database",
	}, nil
}

func verifyBackupChecksum(file *os.File, expected string) error {
	hash := sha256.New()
	if _, err := io.Copy(hash, file); err != nil {
		return fmt.Errorf("could not read backup for SHA-256 verification: %w", err)
	}
	if !strings.EqualFold(fmt.Sprintf("%x", hash.Sum(nil)), expected) {
		return fmt.Errorf("backup SHA-256 does not match the recorded checksum")
	}
	_, err := file.Seek(0, io.SeekStart)
	return err
}

// Cleanup은 임시 스키마를 검증해 삭제하며, 연결 또는 명령 실행 오류를 반환합니다.
func (r *MySQLRestoreRunner) Cleanup(
	ctx context.Context,
	request MySQLRestoreCleanupRequest,
) error {
	if err := validateMySQLRestoreCleanupRequest(request); err != nil {
		return err
	}

	defaultsFile, err :=
		createDefaultsFile(
			mysqlDefaultsFileRequest{
				Host:     request.Host,
				Port:     request.Port,
				Username: request.Username,
				Password: request.Password,
			},
		)

	if err != nil {
		return err
	}

	defer os.Remove(defaultsFile)

	return r.dropTemporaryDatabase(
		ctx,
		defaultsFile,
		request.TemporaryDatabaseName, request.ServerUUID,
	)
}

func (r *MySQLRestoreRunner) createTemporaryDatabase(
	ctx context.Context,
	defaultsFile string,
	temporaryDatabaseName string,
) (string, error) {
	sql :=
		fmt.Sprintf(
			"CREATE DATABASE `%s`; SELECT @@server_uuid",
			temporaryDatabaseName,
		)

	var stderr, stdout strings.Builder

	err :=
		r.commandRunner.Run(
			ctx,
			"mysql",
			[]string{
				"--defaults-extra-file=" + defaultsFile,
				"--skip-reconnect",
				"--batch", "--skip-column-names",
				"--execute",
				sql,
			},
			nil,
			&stdout,
			&stderr,
		)

	if err != nil {
		return "", fmt.Errorf(
			"%w, stderr=%s",
			err,
			stderr.String(),
		)
	}

	uuid := strings.TrimSpace(stdout.String())
	if !regexp.MustCompile(`^[a-fA-F0-9-]{36}$`).MatchString(uuid) {
		return "", fmt.Errorf("생성 서버 UUID 확인 실패")
	}
	return uuid, nil
}

func (r *MySQLRestoreRunner) restoreBackupFile(
	ctx context.Context,
	defaultsFile string,
	backupFile io.Reader,
	temporaryDatabaseName string,
) error {
	var stderr strings.Builder

	err :=
		r.commandRunner.Run(
			ctx,
			"mysql",
			[]string{
				"--defaults-extra-file=" + defaultsFile,
				"--skip-reconnect",
				temporaryDatabaseName,
			},
			backupFile,
			io.Discard,
			&stderr,
		)

	if err != nil {
		return fmt.Errorf(
			"%w, stderr=%s",
			err,
			stderr.String(),
		)
	}

	return nil
}

func (r *MySQLRestoreRunner) dropTemporaryDatabase(
	ctx context.Context,
	defaultsFile string,
	temporaryDatabaseName, serverUUID string,
) error {
	if !regexp.MustCompile(`^[a-fA-F0-9-]{36}$`).MatchString(serverUUID) {
		return fmt.Errorf("정리할 서버의 UUID가 없습니다")
	}
	sql := uuidGuardSQL(serverUUID) + ";" + fmt.Sprintf(
		"DROP DATABASE `%s`",
		temporaryDatabaseName,
	)

	var stderr strings.Builder

	err :=
		r.commandRunner.Run(
			ctx,
			"mysql",
			[]string{
				"--defaults-extra-file=" + defaultsFile,
				"--skip-reconnect",
				"--execute",
				sql,
			},
			nil,
			io.Discard,
			&stderr,
		)

	if err != nil {
		return fmt.Errorf(
			"%w, stderr=%s",
			err,
			stderr.String(),
		)
	}

	return nil
}

type mysqlDefaultsFileRequest struct {
	Host     string
	Port     int
	Username string
	Password string
}

func createDefaultsFile(
	request mysqlDefaultsFileRequest,
) (string, error) {
	tempFile, err :=
		os.CreateTemp(
			"",
			"db-fleetops-mysql-restore-*.cnf",
		)

	if err != nil {
		return "", err
	}

	content :=
		fmt.Sprintf(
			"[client]\nhost=%s\nport=%d\nuser=%s\npassword=%s\n",
			request.Host,
			request.Port,
			request.Username,
			request.Password,
		)

	if _, err := tempFile.WriteString(content); err != nil {
		tempFile.Close()
		os.Remove(tempFile.Name())

		return "", err
	}

	if err := tempFile.Chmod(0600); err != nil {
		tempFile.Close()
		os.Remove(tempFile.Name())

		return "", err
	}

	if err := tempFile.Close(); err != nil {
		os.Remove(tempFile.Name())

		return "", err
	}

	return tempFile.Name(), nil
}

func validateMySQLRestoreRequest(
	request MySQLRestoreRequest,
) error {
	if request.Host == "" {
		return fmt.Errorf("host is required")
	}

	if request.Port <= 0 {
		return fmt.Errorf("port is required")
	}

	if request.Username == "" {
		return fmt.Errorf("username is required")
	}

	if request.BackupFile == "" {
		return fmt.Errorf("backupFile is required")
	}

	if request.TemporaryDatabaseName == "" {
		return fmt.Errorf("temporaryDatabaseName is required")
	}

	if !isSafeDatabaseName(request.TemporaryDatabaseName) {
		return fmt.Errorf(
			"temporaryDatabaseName contains unsafe characters: %s",
			request.TemporaryDatabaseName,
		)
	}

	fileInfo, err :=
		os.Stat(request.BackupFile)

	if err != nil {
		return err
	}

	if fileInfo.IsDir() {
		return fmt.Errorf(
			"backupFile is directory: %s",
			request.BackupFile,
		)
	}

	if fileInfo.Size() <= 0 {
		return fmt.Errorf(
			"backupFile is empty: %s",
			request.BackupFile,
		)
	}

	return nil
}

func validateMySQLRestoreCleanupRequest(
	request MySQLRestoreCleanupRequest,
) error {
	if request.Host == "" {
		return fmt.Errorf("host is required")
	}

	if request.Port <= 0 {
		return fmt.Errorf("port is required")
	}

	if request.Username == "" {
		return fmt.Errorf("username is required")
	}

	if request.TemporaryDatabaseName == "" {
		return fmt.Errorf("temporaryDatabaseName is required")
	}

	if !isSafeDatabaseName(request.TemporaryDatabaseName) {
		return fmt.Errorf(
			"temporaryDatabaseName contains unsafe characters: %s",
			request.TemporaryDatabaseName,
		)
	}

	return nil
}

func isSafeDatabaseName(
	value string,
) bool {
	if value == "" {
		return false
	}

	for _, r := range value {
		if r >= 'a' && r <= 'z' {
			continue
		}

		if r >= 'A' && r <= 'Z' {
			continue
		}

		if r >= '0' && r <= '9' {
			continue
		}

		if r == '_' {
			continue
		}

		return false
	}

	return true
}

// SanitizeDatabaseName은 ASCII 영문자, 숫자, 밑줄 이외의 문자를 바꾸며, 빈 입력에는 기본 이름을 사용합니다.
func SanitizeDatabaseName(
	value string,
) string {
	var builder strings.Builder

	for _, r := range value {
		if r >= 'a' && r <= 'z' {
			builder.WriteRune(r)
			continue
		}

		if r >= 'A' && r <= 'Z' {
			builder.WriteRune(r)
			continue
		}

		if r >= '0' && r <= '9' {
			builder.WriteRune(r)
			continue
		}

		if r == '_' {
			builder.WriteRune(r)
			continue
		}

		builder.WriteRune('_')
	}

	result :=
		builder.String()

	if result == "" {
		return "restore_verify_database"
	}

	return result
}

// 검사와 변경은 같은 mysql 연결에서 실행해 다른 서버로의 재연결을 차단한다.
func uuidGuardSQL(uuid string) string {
	return fmt.Sprintf("SET @fleetops_guard = IF(@@server_uuid='%s','SELECT 1','SELECT fleetops_server_identity_mismatch'); PREPARE fleetops_stmt FROM @fleetops_guard; EXECUTE fleetops_stmt; DEALLOCATE PREPARE fleetops_stmt", uuid)
}
