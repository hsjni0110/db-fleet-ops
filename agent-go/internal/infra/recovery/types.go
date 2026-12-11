package recovery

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
type Runner struct{ BackupDirectory string }
