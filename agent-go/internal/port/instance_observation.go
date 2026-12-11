package port

import (
	"context"
	"time"
)

type ObservationTarget struct {
	DatabaseID    int64  `json:"databaseId"`
	Host          string `json:"host"`
	Port          int    `json:"port"`
	DatabaseName  string `json:"databaseName"`
	Username      string `json:"username"`
	Password      string `json:"password"`
	TargetVersion string `json:"targetVersion"`
}
type InstanceObservation struct {
	DatabaseID    int64     `json:"databaseId"`
	TargetVersion string    `json:"targetVersion"`
	ServerUUID    string    `json:"serverUuid"`
	Status        string    `json:"status"`
	ObservedAt    time.Time `json:"observedAt"`
}
type ObservationSource interface {
	ObservationTargets(context.Context) ([]ObservationTarget, error)
	ReportObservation(context.Context, InstanceObservation) error
}
type InstanceProbe interface {
	Probe(context.Context, ObservationTarget) (string, error)
}
