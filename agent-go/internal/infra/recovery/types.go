package recovery

import (
	"db-fleetops-agent/internal/port"
	"fmt"
)

// Position은 MySQL 바이너리 로그의 바이트 위치를 나타냅니다.
type Position struct {
	File     string `json:"file"`
	Position int    `json:"position"`
}

// Rule은 업무 규칙 위반 건수를 측정하는 제한 시간 내 COUNT 쿼리를 정의합니다.
type Rule struct {
	Code          string `json:"code"`
	Name          string `json:"name"`
	Query         string `json:"query"`
	TimeoutMillis int64  `json:"timeoutMillis"`
}

// Backup은 검증된 덤프를 원본 식별 정보, 로그 위치, 테이블 행 수, 검증 규칙과 연결합니다.
type Backup struct {
	ArtifactID       int64            `json:"artifactId,omitempty"`
	ServerVersion    string           `json:"serverVersion,omitempty"`
	SourceServerUUID string           `json:"sourceServerUuid"`
	Rules            []Rule           `json:"rules"`
	JobID            int64            `json:"jobId"`
	TaskID           int64            `json:"taskId"`
	File             string           `json:"file"`
	Checksum         string           `json:"checksum"`
	CreatedAt        string           `json:"createdAt"`
	Position         Position         `json:"position"`
	Tables           map[string]int64 `json:"tables"`
}

// Request는 제어 서버의 복구 동작, 원본 인증 정보, 승인된 계획 근거를 담습니다.
type Request struct {
	ArchiveID    string         `json:"archiveId,omitempty"`
	DatabaseID   int64          `json:"databaseId"`
	DatabaseName string         `json:"databaseName"`
	Schema       string         `json:"schema"`
	Host         string         `json:"host"`
	Port         int            `json:"port"`
	Username     string         `json:"username"`
	Password     string         `json:"password"`
	Action       string         `json:"action"`
	Purpose      string         `json:"purpose"`
	IncidentAt   string         `json:"incidentAt"`
	RequestID    string         `json:"requestId"`
	CandidateID  string         `json:"candidateId"`
	Plan         map[string]any `json:"plan"`
	Backup       Backup         `json:"backup"`
	Excluded     []string       `json:"excludedTransactions"`
}

// Runner는 복구 근거를 수집하고 로컬 파일과 Docker로 격리된 MySQL 복구 후보를 운영합니다.
type Runner struct {
	// 프로세스 종료 실험에서 파일 확정 경계를 주입한다. 일반 실행에서는 사용하지 않는다.
	publicationBarrier func(string)

	BackupDirectory string
	Runtime         port.InstanceRuntime
	HostID          string
}

// resourceFailure는 실패해도 남아 있을 수 있는 자원과 확인 상태를 작업 결과로 보존한다.
type resourceFailure struct {
	cause              error
	hostID, instanceID string
	resource           port.RuntimeInstance
}

func (e *resourceFailure) Error() string {
	return fmt.Sprintf("%v · 복구 자원 확인 필요 hostId=%s instanceId=%s volumeId=%s runtimeId=%s", e.cause, e.hostID, e.instanceID, e.resource.VolumeID, e.resource.RuntimeID)
}
func (e *resourceFailure) Unwrap() error { return e.cause }
func (e *resourceFailure) result() map[string]any {
	return map[string]any{"error": e.Error(), "candidateId": e.instanceID, "resource": map[string]any{"hostId": e.hostID, "instanceId": e.instanceID, "volumeId": e.resource.VolumeID, "runtimeId": e.resource.RuntimeID, "state": "REQUIRES_INSPECTION"}}
}
