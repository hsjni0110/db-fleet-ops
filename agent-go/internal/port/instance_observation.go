package port

import (
	"context"
	"time"
)

// ObservationTarget은 인증된 Agent가 관측할 DB와 현재 연결 설정 버전을 담는다. 비밀번호는 기록하지 않는다.
type ObservationTarget struct {
	DatabaseID    int64  `json:"databaseId"`
	Host          string `json:"host"`
	Port          int    `json:"port"`
	DatabaseName  string `json:"databaseName"`
	Username      string `json:"username"`
	Password      string `json:"password"`
	TargetVersion string `json:"targetVersion"`
}

// InstanceObservation은 특정 연결 버전에서 측정한 SQL 상태다. Agent 생존 상태와 구분하며 시각은 관측 시점을 뜻한다.
type InstanceObservation struct {
	DatabaseID    int64     `json:"databaseId"`
	TargetVersion string    `json:"targetVersion"`
	ServerUUID    string    `json:"serverUuid"`
	Status        string    `json:"status"`
	ObservedAt    time.Time `json:"observedAt"`
}

// ObservationSource는 관측 대상 조회와 결과 보고만 담당하며 DB 쓰기 권한을 부여하지 않는다.
type ObservationSource interface {
	// ObservationTargets는 현재 Agent에 배정된 대상을 반환한다. 조회 실패는 빈 정상 목록으로 대체하지 않는다.
	ObservationTargets(context.Context) ([]ObservationTarget, error)
	// ReportObservation은 관측 당시 대상 버전과 결과를 보고한다. 오래된 대상의 결과는 서버에서 거절될 수 있다.
	ReportObservation(context.Context, InstanceObservation) error
}

// InstanceProbe는 MySQL에 접속해 실제 서버 식별자를 읽는 경계다. 변경 SQL을 실행하지 않는다.
type InstanceProbe interface {
	// Probe는 서버 UUID를 반환하며 접속·조회 실패는 오류로 반환한다. 시간 제한은 호출 컨텍스트를 따른다.
	Probe(context.Context, ObservationTarget) (string, error)
}
