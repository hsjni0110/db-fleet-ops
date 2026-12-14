package replication

import (
	"context"
	"db-fleetops-agent/internal/infra/routing"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
)

type Handler struct {
	Builder SeedBuilder
	Router  *routing.HAProxy
}

func (h *Handler) Supports(kind string) bool {
	return kind == "MYSQL_REPLICA_CREATE" || kind == "MYSQL_REPLICA_RETIRE"
}

func (h *Handler) Handle(ctx context.Context, task port.Task) (string, error) {
	var request CreateReplica
	if json.Unmarshal([]byte(task.ParametersJSON), &request) != nil {
		return "", fmt.Errorf("%w: Replica 명령 형식 오류", port.ErrNoSideEffect)
	}
	if task.TaskType == "MYSQL_REPLICA_RETIRE" {
		return h.retire(ctx, request)
	}
	stage := "SEED"
	seed, err := h.Builder.Build(ctx, request)
	if err == nil {
		stage = "REPLICATION"
		err = StartReplication(ctx, request, seed)
	}
	var proxy routing.Resource
	if err == nil && h.Router != nil {
		stage = "ROUTING"
		proxy, err = h.Router.Ensure(ctx, request.ClusterID, request.ProxyRuntimeID)
	}
	result := struct {
		SeedResult
		Proxy      routing.Resource `json:"proxy"`
		InstanceID string           `json:"instanceId"`
		VolumeID   string           `json:"volumeId"`
		HostID     string           `json:"hostId"`
		Error      string           `json:"error,omitempty"`
	}{SeedResult: seed, Proxy: proxy, InstanceID: request.InstanceID, VolumeID: request.InstanceID, HostID: h.Builder.HostID}
	if err != nil {
		result.Verified = false
		result.Error = stage + ": " + err.Error()
	}
	raw, marshalErr := json.Marshal(result)
	return string(raw), marshalErr
}
