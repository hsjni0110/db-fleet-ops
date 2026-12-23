package port

// HAObservationTarget은 서버 식별과 정책 버전을 고정한 관측 요청이다. TimeoutMillis는 밀리초 단위다.
type HAObservationTarget struct {
	ClusterID       string `json:"clusterId"`
	InstanceID      string `json:"instanceId"`
	ServerUUID      string `json:"serverUuid"`
	RuntimeID       string `json:"runtimeId"`
	HostID          string `json:"hostId"`
	TopologyVersion int64  `json:"topologyVersion"`
	PolicyVersion   int64  `json:"policyVersion"`
	ProbeID         string `json:"probeId"`
	TimeoutMillis   int64  `json:"timeoutMillis"`
}

// HAObservation은 개별 관측 요청의 SQL 상태 결과다. Healthy만으로 승격 권한이나 데이터 최신성을 보장하지 않는다.
type HAObservation struct {
	ClusterID       string `json:"clusterId"`
	InstanceID      string `json:"instanceId"`
	ServerUUID      string `json:"serverUuid"`
	TopologyVersion int64  `json:"topologyVersion"`
	PolicyVersion   int64  `json:"policyVersion"`
	ProbeID         string `json:"probeId"`
	Healthy         bool   `json:"healthy"`
}
