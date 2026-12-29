package port

import "time"

// ReplicationTarget은 복제 관측에 필요한 출처와 토폴로지 버전이다. 인증 비밀은 로그에 남기지 않는다.
type ReplicationTarget struct {
	ClusterID        string `json:"clusterId"`
	TopologyVersion  int64  `json:"topologyVersion"`
	SourceInstanceID string `json:"sourceInstanceId"`
	InstanceID       string `json:"instanceId"`
	Username         string `json:"username"`
	Password         string `json:"password"`
	ProxyRuntimeID   string `json:"proxyRuntimeId"`
}

// RoutingDecision은 특정 토폴로지 버전에 한정된 라우팅 결정이다. PrimaryReady의 nil은 값 미제공을 뜻한다.
type RoutingDecision struct {
	PrimaryReady     *bool  `json:"primaryReady,omitempty"`
	ClusterID        string `json:"clusterId"`
	TopologyVersion  int64  `json:"topologyVersion"`
	InstanceID       string `json:"instanceId"`
	SourceInstanceID string `json:"sourceInstanceId"`
	ProxyRuntimeID   string `json:"proxyRuntimeId"`
	Mode             string `json:"mode"`
}

// ReplicationObservation은 수신·적용 GTID와 스레드 상태를 함께 보고한다. LagSeconds는 초 단위이며 0만으로 동기화를 보장하지 않는다.
type ReplicationObservation struct {
	PrimaryExecutedGTID string    `json:"primaryExecutedGtid"`
	UnreceivedGTID      string    `json:"unreceivedGtid"`
	PendingGTID         string    `json:"pendingGtid"`
	GTIDComparisonValid bool      `json:"gtidComparisonValid"`
	PrimaryUUID         string    `json:"primaryUuid"`
	PrimaryWritable     bool      `json:"primaryWritable"`
	ServerUUID          string    `json:"serverUuid"`
	SourceUUID          string    `json:"sourceUuid"`
	ExecutedGTID        string    `json:"executedGtid"`
	ReceivedGTID        string    `json:"receivedGtid"`
	MissingGTID         string    `json:"missingGtid"`
	ErrantGTID          string    `json:"errantGtid"`
	ReceiverRunning     bool      `json:"receiverRunning"`
	ApplierRunning      bool      `json:"applierRunning"`
	ReadOnly            bool      `json:"readOnly"`
	SuperReadOnly       bool      `json:"superReadOnly"`
	AutoPosition        bool      `json:"autoPosition"`
	Filtered            bool      `json:"filtered"`
	LagSeconds          int64     `json:"lagSeconds"`
	ReceiverError       int       `json:"receiverError"`
	ApplierError        int       `json:"applierError"`
	ObservedAt          time.Time `json:"observedAt"`
	Error               string    `json:"error"`
}
