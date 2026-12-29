package backup

import (
	"bufio"
	"context"
	"crypto/sha256"
	"db-fleetops-agent/internal/port"
	"encoding/hex"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	binlogHeaderBytes   = 4
	jsonSafeIntegerBits = 53
)

// MySQLDumpRequest는 원본 연결과 덤프 저장 위치를 지정하며, Compression은 현재 적용하지 않습니다.
type MySQLDumpRequest struct {
	Protection bool

	ExpectedServerUUID string
	Host               string
	Port               int
	Username           string
	Password           string
	DatabaseName       string
	BackupDirectory    string
	Compression        bool
}

// MySQLDumpResult는 저장된 덤프와 체크섬을 나타내며, 수집을 활성화한 경우 원본 식별 정보와 로그 위치를 포함합니다.
type MySQLDumpResult struct {
	ServerVersion string `json:"serverVersion,omitempty"`
	SourceBound   bool   `json:"sourceBound"`

	Scope            string          `json:"scope"`
	SourceServerUUID string          `json:"sourceServerUuid,omitempty"`
	Status           string          `json:"status"`
	BackupFile       string          `json:"backupFile"`
	FileSizeBytes    int64           `json:"fileSizeBytes"`
	ChecksumSHA256   string          `json:"checksumSha256"`
	CreatedAt        string          `json:"createdAt"`
	Message          string          `json:"message"`
	BinlogPosition   *BinlogPosition `json:"binlogPosition,omitempty"`
}

// BinlogPosition은 덤프 헤더에 기록된 바이너리 로그 파일과 바이트 위치를 나타냅니다.
type BinlogPosition struct {
	File     string `json:"file"`
	Position uint64 `json:"position"`
}

// MySQLDumpRunner는 로컬 mysqldump 실행 파일로 논리 백업을 생성합니다.
type MySQLDumpRunner struct {
	captureBinlogPosition bool
}

// NewMySQLDumpRunner는 덤프에 원본 UUID와 바이너리 로그 좌표를 포함할지 설정합니다.
func NewMySQLDumpRunner(captureBinlogPosition bool) *MySQLDumpRunner {
	return &MySQLDumpRunner{captureBinlogPosition: captureBinlogPosition}
}

// Run은 논리 덤프를 저장하고 파일 내용과 체크섬을 검증합니다.
// 실패 시 오류를 반환하며, 저장 위치에 불완전한 덤프가 남을 수 있습니다.
func (r *MySQLDumpRunner) Run(
	ctx context.Context,
	request MySQLDumpRequest,
) (result MySQLDumpResult, err error) {
	started := false
	defer func() {
		if err != nil && !started {
			err = fmt.Errorf("%w: %v", port.ErrNoSideEffect, err)
		}
	}()
	if request.Host == "" {
		return MySQLDumpResult{}, fmt.Errorf("host is required")
	}

	if request.Port <= 0 {
		return MySQLDumpResult{}, fmt.Errorf("port is required")
	}

	if request.Username == "" {
		return MySQLDumpResult{}, fmt.Errorf("username is required")
	}

	if request.DatabaseName == "" {
		return MySQLDumpResult{}, fmt.Errorf("databaseName is required")
	}

	if request.BackupDirectory == "" {
		return MySQLDumpResult{}, fmt.Errorf("backupDirectory is required")
	}

	if err := os.MkdirAll(
		request.BackupDirectory,
		0700,
	); err != nil {
		return MySQLDumpResult{}, err
	}

	defaultsFile, err :=
		createDefaultsFile(request)

	if err != nil {
		return MySQLDumpResult{}, err
	}

	defer os.Remove(defaultsFile)
	var serverUUID string
	if r.captureBinlogPosition || request.ExpectedServerUUID != "" {
		value, err := exec.CommandContext(ctx, "mysql", "--defaults-extra-file="+defaultsFile, "--batch", "--skip-column-names", "-e", "SELECT @@server_uuid").Output()
		if err != nil {
			return MySQLDumpResult{}, fmt.Errorf("backup source UUID query failed")
		}
		serverUUID = strings.TrimSpace(string(value))
		if !regexp.MustCompile(`^[a-fA-F0-9-]{36}$`).MatchString(serverUUID) {
			return MySQLDumpResult{}, fmt.Errorf("invalid backup source UUID")
		}
	}

	if request.ExpectedServerUUID != "" && serverUUID != request.ExpectedServerUUID {
		return MySQLDumpResult{}, fmt.Errorf("백업 원본 UUID가 관측 대상과 다릅니다")
	}

	versionRaw, versionErr := exec.CommandContext(ctx, "mysql", "--defaults-extra-file="+defaultsFile, "--batch", "--skip-column-names", "-e", "SELECT VERSION()").Output()
	version := ""
	if versionErr == nil {
		version = strings.TrimSpace(string(versionRaw))
	}
	if request.Protection && version != "8.4.13" {
		return MySQLDumpResult{}, fmt.Errorf("보호 백업은 검증된 MySQL 8.4.13 프로필만 지원합니다")
	}
	dumpCommand := "mysqldump"
	if strings.HasPrefix(version, "8.0.") {
		if _, lookupErr := exec.LookPath("mysqldump80"); lookupErr != nil {
			return MySQLDumpResult{}, fmt.Errorf("MySQL 8.0 호환 덤프 도구가 없습니다")
		}
		dumpCommand = "mysqldump80"
	}
	outputFile, err :=
		newDumpFile(request.BackupDirectory, request.DatabaseName)

	if err != nil {
		return MySQLDumpResult{}, err
	}

	defer outputFile.Close()
	backupFile := outputFile.Name()

	args := logicalDumpArguments(defaultsFile)
	if request.Protection {
		if request.ExpectedServerUUID == "" {
			return MySQLDumpResult{}, fmt.Errorf("보호 백업에는 관측된 출처 UUID가 필요합니다")
		}
		// 덤프 세션 자체에서 출처를 검사한다. DNS/Proxy가 달라져도 다른 서버의 덤프는 실패한다.
		args = append(args, "--init-command=SET SESSION sql_mode=IF(@@server_uuid='"+serverUUID+"' AND VERSION()='8.4.13',@@sql_mode,'FLEETOPS_SOURCE_MISMATCH')")
	}
	if r.captureBinlogPosition || request.Protection {
		args = append(args, "--source-data=2")
	}
	command := exec.CommandContext(ctx, dumpCommand, append(args, request.DatabaseName)...)

	command.Stdout = outputFile

	started = true
	if commandError := command.Run(); commandError != nil {
		return MySQLDumpResult{}, commandError
	}

	if request.ExpectedServerUUID != "" {
		value, err := exec.CommandContext(ctx, "mysql", "--defaults-extra-file="+defaultsFile, "--batch", "--skip-column-names", "-e", "SELECT @@server_uuid").Output()
		if err != nil || strings.TrimSpace(string(value)) != request.ExpectedServerUUID {
			return MySQLDumpResult{}, fmt.Errorf("백업 후 원본 UUID 확인 실패 · 산출물 사용 금지")
		}
	}

	var position *BinlogPosition
	if r.captureBinlogPosition || request.Protection {
		position, err = readBinlogPosition(backupFile)
		if err != nil {
			return MySQLDumpResult{}, err
		}
	}

	if err = outputFile.Sync(); err != nil {
		return MySQLDumpResult{}, err
	}
	directory, e := os.Open(request.BackupDirectory)
	if e != nil {
		return MySQLDumpResult{}, e
	}
	e = directory.Sync()
	directory.Close()
	if e != nil {
		return MySQLDumpResult{}, e
	}
	verificationResult, err :=
		VerifyBackupOrError(
			ctx,
			backupFile,
		)

	if err != nil {
		return MySQLDumpResult{}, err
	}

	return MySQLDumpResult{
		ServerVersion:    version,
		SourceBound:      request.Protection,
		Scope:            "SCHEMA",
		Status:           "VERIFIED",
		SourceServerUUID: serverUUID,
		BackupFile:       backupFile,
		FileSizeBytes:    verificationResult.FileSizeBytes,
		ChecksumSHA256:   verificationResult.ChecksumSHA256,
		CreatedAt:        time.Now().Format(time.RFC3339),
		Message:          verificationResult.Message,
		BinlogPosition:   position,
	}, nil
}

var binlogPositionComment = regexp.MustCompile(`^-- CHANGE (?:REPLICATION SOURCE TO SOURCE_LOG_FILE|MASTER TO MASTER_LOG_FILE)='([A-Za-z0-9_.-]+)', +(?:SOURCE|MASTER)_LOG_POS=([0-9]+);$`)

func readBinlogPosition(path string) (*BinlogPosition, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()

	scanner := bufio.NewScanner(file)
	for scanner.Scan() {
		line := scanner.Text()
		if strings.HasPrefix(line, "-- Table structure") || strings.HasPrefix(line, "CREATE ") {
			break
		}
		match := binlogPositionComment.FindStringSubmatch(line)
		if match == nil {
			continue
		}
		position, err := strconv.ParseUint(match[2], 10, jsonSafeIntegerBits)
		if err != nil || position < binlogHeaderBytes {
			return nil, fmt.Errorf("invalid binary log position in dump header")
		}
		return &BinlogPosition{File: match[1], Position: position}, nil
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	return nil, fmt.Errorf("binary log position is missing from dump header")
}

func createDefaultsFile(
	request MySQLDumpRequest,
) (string, error) {
	tempFile, err :=
		os.CreateTemp(
			"",
			"db-fleetops-mysql-*.cnf",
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

func checksumSHA256(
	filePath string,
) (string, error) {
	fileBytes, err :=
		os.ReadFile(filePath)

	if err != nil {
		return "", err
	}

	sum :=
		sha256.Sum256(fileBytes)

	return hex.EncodeToString(sum[:]), nil
}

func sanitizeFileName(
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

		if r == '_' || r == '-' {
			builder.WriteRune(r)
			continue
		}

		builder.WriteRune('_')
	}

	result :=
		builder.String()

	if result == "" {
		return "database"
	}

	return result
}

// logicalDumpArguments는 원본의 일관된 읽기를 유지하고 복원 대상의 불필요한 잠금을 제거한다.
func logicalDumpArguments(defaultsFile string) []string {
	return []string{
		"--defaults-extra-file=" + defaultsFile,
		"--single-transaction",
		"--quick",
		// 임시 DB 복원에 불필요한 잠금과 MyISAM 인덱스 제어 구문을 생성하지 않는다.
		"--skip-add-locks",
		"--skip-disable-keys",
		"--routines",
		"--triggers",
		"--events",
		"--set-gtid-purged=OFF",
	}
}
