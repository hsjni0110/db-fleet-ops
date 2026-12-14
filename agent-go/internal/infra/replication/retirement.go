package replication

import (
	"context"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"time"
)

type retirementResult struct {
	InstanceID    string `json:"instanceId"`
	HostID        string `json:"hostId"`
	RuntimeID     string `json:"runtimeId"`
	Verified      bool   `json:"verified"`
	Removed       bool   `json:"removed"`
	DrainTimedOut bool   `json:"drainTimedOut"`
	Error         string `json:"error,omitempty"`
}

func (h *Handler) retire(ctx context.Context, r CreateReplica) (string, error) {
	result := retirementResult{InstanceID: r.InstanceID, HostID: h.Builder.HostID, RuntimeID: r.RuntimeID}
	finish := func(err error) (string, error) {
		if err != nil {
			result.Error = "읽기 배출 또는 실제 컨테이너 종료 확인 실패"
		}
		encoded, marshalErr := json.Marshal(result)
		return string(encoded), marshalErr
	}
	if h.Router == nil || r.DrainTimeoutSeconds < 1 || r.DrainTimeoutSeconds > 30 || r.RuntimeID == "" || r.ExpectedServerUUID == "" || r.CommandID == "" {
		return "", fmt.Errorf("%w: Replica 배출 명령 식별 오류", port.ErrNoSideEffect)
	}
	ref := port.InstanceRef{HostID: h.Builder.HostID, InstanceID: r.InstanceID, RuntimeID: r.RuntimeID, VolumeID: r.InstanceID, CommandID: r.CommandID}
	if _, err := h.Builder.Runtime.Inspect(ctx, ref); err != nil {
		return finish(err)
	}
	db, err := openDatabase("fleetops-db-"+r.InstanceID, r.Username, r.Password)
	if err != nil {
		return finish(err)
	}
	defer db.Close()
	var uuid string
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid); err != nil || uuid != r.ExpectedServerUUID {
		return finish(fmt.Errorf("정리 대상 UUID 불일치"))
	}
	decision := port.RoutingDecision{ClusterID: r.ClusterID, TopologyVersion: r.TopologyVersion, InstanceID: r.InstanceID, SourceInstanceID: r.Source.InstanceID, ProxyRuntimeID: r.ProxyRuntimeID, Mode: "drain"}
	drained, err := h.Router.Drain(ctx, decision, time.Duration(r.DrainTimeoutSeconds)*time.Second, func(ctx context.Context) (int, error) {
		var count int
		err := db.QueryRowContext(ctx, "SELECT COUNT(*) FROM information_schema.processlist WHERE USER=?", r.ServiceUsername).Scan(&count)
		return count, err
	})
	if err != nil {
		return finish(err)
	}
	if !drained {
		result.Verified = true
		result.DrainTimedOut = true
		return finish(nil)
	}
	if err = h.Builder.Runtime.Stop(ctx, ref); err != nil {
		return finish(err)
	}
	if err = h.Builder.Runtime.Remove(ctx, ref); err != nil {
		return finish(err)
	}
	result.Verified = true
	result.Removed = true
	return finish(nil)
}
