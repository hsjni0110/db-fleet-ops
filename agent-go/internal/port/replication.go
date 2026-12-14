package port

import "time"

type ReplicationTarget struct {
	ClusterID        string `json:"clusterId"`
	TopologyVersion  int64  `json:"topologyVersion"`
	SourceInstanceID string `json:"sourceInstanceId"`
	InstanceID       string `json:"instanceId"`
	Username         string `json:"username"`
	Password         string `json:"password"`
	ProxyRuntimeID   string `json:"proxyRuntimeId"`
}

type RoutingDecision struct {
	PrimaryReady     *bool  `json:"primaryReady,omitempty"`
	ClusterID        string `json:"clusterId"`
	TopologyVersion  int64  `json:"topologyVersion"`
	InstanceID       string `json:"instanceId"`
	SourceInstanceID string `json:"sourceInstanceId"`
	ProxyRuntimeID   string `json:"proxyRuntimeId"`
	Mode             string `json:"mode"`
}

type ReplicationObservation struct {
	PrimaryUUID     string    `json:"primaryUuid"`
	PrimaryWritable bool      `json:"primaryWritable"`
	ServerUUID      string    `json:"serverUuid"`
	SourceUUID      string    `json:"sourceUuid"`
	ExecutedGTID    string    `json:"executedGtid"`
	ReceivedGTID    string    `json:"receivedGtid"`
	MissingGTID     string    `json:"missingGtid"`
	ErrantGTID      string    `json:"errantGtid"`
	ReceiverRunning bool      `json:"receiverRunning"`
	ApplierRunning  bool      `json:"applierRunning"`
	ReadOnly        bool      `json:"readOnly"`
	SuperReadOnly   bool      `json:"superReadOnly"`
	AutoPosition    bool      `json:"autoPosition"`
	Filtered        bool      `json:"filtered"`
	LagSeconds      int64     `json:"lagSeconds"`
	ReceiverError   int       `json:"receiverError"`
	ApplierError    int       `json:"applierError"`
	ObservedAt      time.Time `json:"observedAt"`
	Error           string    `json:"error"`
}
