package replication

import (
	"context"
	"db-fleetops-agent/internal/port"
	"strings"
)

// 관리 경로는 컨테이너 내부 SQL을 실행한다. 데이터 네트워크 장애와 Docker/DB 장애를 구분한다.
func ManagementProbe(ctx context.Context, runtime port.InstanceRuntime, target port.HAObservationTarget) port.HAObservation {
	result := port.HAObservation{ClusterID: target.ClusterID, InstanceID: target.InstanceID, ServerUUID: target.ServerUUID,
		TopologyVersion: target.TopologyVersion, PolicyVersion: target.PolicyVersion, ProbeID: target.ProbeID}
	actual, err := runtime.Inspect(ctx, port.InstanceRef{HostID: target.HostID, InstanceID: target.InstanceID, RuntimeID: target.RuntimeID, VolumeID: target.InstanceID})
	if err != nil {
		result.ServerUUID = ""
		return result
	}
	if actual.State != "running" {
		return result
	}
	command := rootCommand(ctx, actual.RuntimeID, "mysql", "--batch", "--skip-column-names", "--skip-reconnect")
	command.Stdin = strings.NewReader("SELECT @@server_uuid, @@global.read_only, @@global.super_read_only;")
	output, err := command.Output()
	if err != nil {
		return result
	}
	values := strings.Fields(string(output))
	if len(values) != 3 {
		result.ServerUUID = ""
		return result
	}
	result.ServerUUID = values[0]
	result.Healthy = values[1] == "0" && values[2] == "0"
	return result
}
