package config

import (
	"os"
	"strconv"
	"time"
)

// Config는 환경 변수에서 읽은 연결, 저장 경로, 실행 주기 설정을 담습니다.
type Config struct {
	ControlPlaneURL             string
	AgentID                     string
	AgentToken                  string
	AgentName                   string
	AgentVersion                string
	AgentStateFile              string
	BackupDirectory             string
	BackupCaptureBinlogPosition bool
	HeartbeatIntervalSeconds    int
	PollIntervalSeconds         int
	LeaseRenewalIntervalSeconds int
	TaskLeaseDurationSeconds    int
}

// Load는 환경 변수를 읽으며, 누락된 값이나 잘못된 정수에는 기본값을 사용합니다.
func Load() Config {
	return Config{
		ControlPlaneURL:             getEnv("CONTROL_PLANE_URL", "http://localhost:8080"),
		AgentID:                     getEnv("AGENT_ID", ""),
		AgentToken:                  getEnv("AGENT_TOKEN", ""),
		AgentName:                   getEnv("AGENT_NAME", "local-agent"),
		AgentVersion:                getEnv("AGENT_VERSION", "0.1.0"),
		AgentStateFile:              getEnv("AGENT_STATE_FILE", "./agent-state.json"),
		BackupDirectory:             getEnv("BACKUP_DIRECTORY", "/tmp/db-fleetops-backups"),
		BackupCaptureBinlogPosition: getEnv("BACKUP_CAPTURE_BINLOG_POSITION", "false") == "true",
		HeartbeatIntervalSeconds:    getEnvInt("HEARTBEAT_INTERVAL_SECONDS", 10),
		PollIntervalSeconds:         getEnvInt("POLL_INTERVAL_SECONDS", 5),
		LeaseRenewalIntervalSeconds: getEnvInt("LEASE_RENEWAL_INTERVAL_SECONDS", 20),
		TaskLeaseDurationSeconds:    getEnvInt("TASK_LEASE_DURATION_SECONDS", 60),
	}
}

// LeaseRenewalInterval은 초 단위 임대 갱신 설정을 시간 간격으로 변환합니다.
func (c Config) LeaseRenewalInterval() time.Duration {
	return time.Duration(c.LeaseRenewalIntervalSeconds) * time.Second
}

// TaskLeaseDuration은 초 단위 작업 임대 설정을 시간 간격으로 변환합니다.
func (c Config) TaskLeaseDuration() time.Duration {
	return time.Duration(c.TaskLeaseDurationSeconds) * time.Second
}

// HeartbeatInterval은 초 단위 하트비트 설정을 시간 간격으로 변환합니다.
func (c Config) HeartbeatInterval() time.Duration {
	return time.Duration(c.HeartbeatIntervalSeconds) * time.Second
}

// PollInterval은 초 단위 작업 폴링 설정을 시간 간격으로 변환합니다.
func (c Config) PollInterval() time.Duration {
	return time.Duration(c.PollIntervalSeconds) * time.Second
}

func getEnv(key string, defaultValue string) string {
	value := os.Getenv(key)

	if value == "" {
		return defaultValue
	}

	return value
}

func getEnvInt(key string, defaultValue int) int {
	value := os.Getenv(key)

	if value == "" {
		return defaultValue
	}

	parsed, err := strconv.Atoi(value)

	if err != nil {
		return defaultValue
	}

	return parsed
}
