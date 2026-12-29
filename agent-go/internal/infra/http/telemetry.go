package http

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
)

// TelemetryTargets는 인증된 Agent 소유의 관리형 DB만 조회한다.
func (c *ControlPlaneClient) TelemetryTargets(ctx context.Context) ([]port.TelemetryTarget, error) {
	var targets []port.TelemetryTarget
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/telemetry/targets", c.agentID), map[string]string{"agentToken": c.agentToken}, &targets)
	return targets, err
}

// ReportTelemetry는 부하 관측만 보고하며 HA 상태를 변경하지 않는다.
func (c *ControlPlaneClient) ReportTelemetry(ctx context.Context, observation port.NodeTelemetry) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/telemetry/observations", c.agentID), map[string]any{"agentToken": c.agentToken, "observation": observation}, nil)
}
