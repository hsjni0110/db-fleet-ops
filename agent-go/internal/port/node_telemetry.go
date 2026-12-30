package port

import "time"

// TelemetryTarget은 관리 중인 컨테이너와 MySQL 관측 출처를 고정한다. 인증 정보는 저장하지 않는다.
type TelemetryTarget struct {
	InstanceID string `json:"instanceId"`
	HostID     string `json:"hostId"`
	RuntimeID  string `json:"runtimeId"`
	ServerUUID string `json:"serverUuid"`
	Username   string `json:"username"`
	Password   string `json:"password"`
}

// NodeTelemetry는 컨테이너별 관측값이다. nil은 미수집이며 0과 구분한다. CPU 100%는 코어 하나다.
type NodeTelemetry struct {
	InstanceID               string    `json:"instanceId"`
	RuntimeID                string    `json:"runtimeId"`
	ServerUUID               string    `json:"serverUuid"`
	ObservedAt               time.Time `json:"observedAt"`
	CPUPercent               *float64  `json:"cpuPercent"`
	MemoryBytes              *float64  `json:"memoryBytes"`
	MemoryLimitBytes         *float64  `json:"memoryLimitBytes"`
	DiskReadBytesPerSecond   *float64  `json:"diskReadBytesPerSecond"`
	DiskWriteBytesPerSecond  *float64  `json:"diskWriteBytesPerSecond"`
	SelectPerSecond          *float64  `json:"selectPerSecond"`
	Connections              *float64  `json:"connections"`
	CPUCapacityPercent       *float64  `json:"cpuCapacityPercent"`
	UserSelectPerSecond      *float64  `json:"userSelectPerSecond"`
	ActiveQueries            *float64  `json:"activeQueries"`
	LockWaits                *float64  `json:"lockWaits"`
	HostCPUPercent           *float64  `json:"hostCpuPercent"`
	HostMemoryAvailableBytes *float64  `json:"hostMemoryAvailableBytes"`
	Error                    string    `json:"error"`
}
