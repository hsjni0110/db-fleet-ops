package port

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

type HAObservation struct {
	ClusterID       string `json:"clusterId"`
	InstanceID      string `json:"instanceId"`
	ServerUUID      string `json:"serverUuid"`
	TopologyVersion int64  `json:"topologyVersion"`
	PolicyVersion   int64  `json:"policyVersion"`
	ProbeID         string `json:"probeId"`
	Healthy         bool   `json:"healthy"`
}
