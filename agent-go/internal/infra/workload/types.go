package workload

import "time"

// Command은 제어 서버가 발급한 일회성 실행 명령이다.
type Command struct {
	LastSequence  int64     `json:"lastSequence"`
	State         string    `json:"state"`
	ID            string    `json:"id"`
	ClusterID     string    `json:"clusterId"`
	HostID        string    `json:"hostId"`
	Kind          string    `json:"kind"`
	Spec          Spec      `json:"spec"`
	Endpoint      Endpoint  `json:"endpoint"`
	Deadline      time.Time `json:"deadline"`
	StopRequested bool      `json:"stopRequested"`
	CPU           float64   `json:"cpu"`
	MemoryBytes   int64     `json:"memoryBytes"`
	StorageBytes  int64     `json:"storageBytes"`
}

// Endpoint은 기존 서비스 계정의 접속 정보이며 결과에 포함하지 않는다.
type Endpoint struct {
	ServerUUID string `json:"serverUuid,omitempty"`
	Host       string `json:"host"`
	Port       int    `json:"port"`
	Username   string `json:"username"`
	Password   string `json:"password"`
}

// Spec은 메타데이터 대상과 입력 생성 규칙을 고정한다.
type Spec struct {
	Operation           string   `json:"operation,omitempty"`
	Query               string   `json:"query,omitempty"`
	Target              string   `json:"target,omitempty"`
	ReplicaInstanceID   string   `json:"replicaInstanceId,omitempty"`
	QueryTimeoutSeconds int      `json:"queryTimeoutSeconds,omitempty"`
	DatabaseName        string   `json:"databaseName"`
	TableName           string   `json:"tableName"`
	Fingerprint         string   `json:"fingerprint"`
	Rules               []Rule   `json:"rules"`
	ForeignKeyRules     []FKRule `json:"foreignKeyRules"`
	Options             Options  `json:"options"`
}

// Rule은 한 컬럼의 문자열 기반 생성 규칙이다.
type Rule struct {
	Column      string   `json:"column"`
	Kind        string   `json:"kind"`
	Value       string   `json:"value"`
	Start       string   `json:"start"`
	Step        string   `json:"step"`
	Min         string   `json:"min"`
	Max         string   `json:"max"`
	Values      []string `json:"values"`
	Template    string   `json:"template"`
	NullPercent int      `json:"nullPercent"`
}

// FKRule은 복합 외래키의 기존 키 튜플을 지정한다.
type FKRule struct {
	Constraint string     `json:"constraint"`
	Tuples     [][]string `json:"tuples"`
}

// Options은 연결 수와 도착률 및 절대 실행량을 제한한다.
type Options struct {
	Concurrency        int   `json:"concurrency"`
	TPS                int   `json:"tps"`
	DurationSeconds    int   `json:"durationSeconds"`
	RowsPerTransaction int   `json:"rowsPerTransaction"`
	Seed               int64 `json:"seed"`
}

// Column은 실제 DB 컬럼 메타데이터이다.
type Column struct {
	Name         string  `json:"name"`
	DataType     string  `json:"dataType"`
	ColumnType   string  `json:"columnType"`
	Nullable     bool    `json:"nullable"`
	DefaultValue *string `json:"defaultValue"`
	Extra        string  `json:"extra"`
	MaxLength    *int64  `json:"maxLength"`
	Precision    *int64  `json:"precision"`
	Scale        *int64  `json:"scale"`
}

// Index은 컬럼 순서를 보존한 인덱스 메타데이터이다.
type Index struct {
	Name    string   `json:"name"`
	Unique  bool     `json:"unique"`
	Columns []string `json:"columns"`
}

// ForeignKey은 참조 컬럼 순서를 보존한 외래키 메타데이터이다.
type ForeignKey struct {
	Name              string   `json:"name"`
	Columns           []string `json:"columns"`
	ReferencedSchema  string   `json:"referencedSchema"`
	ReferencedTable   string   `json:"referencedTable"`
	ReferencedColumns []string `json:"referencedColumns"`
}

// Check은 CHECK 제약의 메타데이터이다.
type Check struct {
	Name   string `json:"name"`
	Clause string `json:"clause"`
}

// Trigger은 조회 가능한 트리거 메타데이터이다.
type Trigger struct {
	Name      string `json:"name"`
	Event     string `json:"event"`
	Statement string `json:"statement"`
}

// Schema은 실행 가능 여부와 구조 fingerprint를 포함한 스키마이다.
type Schema struct {
	DatabaseName   string       `json:"databaseName"`
	TableName      string       `json:"tableName"`
	Engine         string       `json:"engine"`
	Fingerprint    string       `json:"fingerprint"`
	Columns        []Column     `json:"columns"`
	Indexes        []Index      `json:"indexes"`
	ForeignKeys    []ForeignKey `json:"foreignKeys"`
	Checks         []Check      `json:"checks"`
	Triggers       []Trigger    `json:"triggers"`
	BlockedReasons []string     `json:"blockedReasons"`
}

// Report은 단조 증가 순번과 종료 확인 여부를 포함한 Agent 보고이다.
type Report struct {
	Sequence       int64  `json:"sequence"`
	State          string `json:"state"`
	Result         any    `json:"result"`
	Reason         string `json:"reason"`
	RuntimeStopped bool   `json:"runtimeStopped"`
}

// ErrorSample은 코드별 최초 오류 원문과 요청 위치다. 원문에는 DB가 반환한 충돌 값이 포함될 수 있다.
type ErrorSample struct {
	Message       string `json:"message,omitempty"`
	Code          string `json:"code"`
	Phase         string `json:"phase"`
	RequestNumber int64  `json:"requestNumber"`
	SQLState      string `json:"sqlState,omitempty"`
}

// Result은 확정 커밋과 결과 미확정 트랜잭션을 구분한 집계이다.
type Result struct {
	CompletedQueries int64            `json:"completedQueries"`
	ReadRows         int64            `json:"readRows"`
	ReadBytes        int64            `json:"readBytes"`
	ActualQPS        float64          `json:"actualQps"`
	ServedBy         map[string]int64 `json:"servedBy,omitempty"`
	Attempted        int64            `json:"attempted"`
	Committed        int64            `json:"committed"`
	Failed           int64            `json:"failed"`
	Unknown          int64            `json:"unknown"`
	NotStarted       int64            `json:"notStarted"`
	InsertedRows     int64            `json:"insertedRows"`
	ElapsedSeconds   float64          `json:"elapsedSeconds"`
	ActualTPS        float64          `json:"actualTps"`
	P50              float64          `json:"p50Millis"`
	P95              float64          `json:"p95Millis"`
	P99              float64          `json:"p99Millis"`
	Errors           map[string]int64 `json:"errors"`
	ErrorSamples     []ErrorSample    `json:"errorSamples,omitempty"`
	Complete         bool             `json:"complete"`
}
