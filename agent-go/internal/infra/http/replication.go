package http

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
	"time"
)

func (c *ControlPlaneClient) ReplicationTargets(ctx context.Context) ([]port.ReplicationTarget, error) {
	var targets []port.ReplicationTarget
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/replication/targets", c.agentID), map[string]string{"agentToken": c.agentToken}, &targets)
	return targets, err
}

func (c *ControlPlaneClient) ReportReplication(ctx context.Context, target port.ReplicationTarget, observation port.ReplicationObservation) (port.RoutingDecision, error) {
	var decision port.RoutingDecision
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/replication/observations", c.agentID), map[string]any{"agentToken": c.agentToken, "instanceId": target.InstanceID, "topologyVersion": target.TopologyVersion, "observation": observation}, &decision)
	return decision, err
}

func (c *ControlPlaneClient) ReportRouting(ctx context.Context, decision port.RoutingDecision, applied bool) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/replication/routing", c.agentID), map[string]any{
		"agentToken": c.agentToken, "instanceId": decision.InstanceID, "topologyVersion": decision.TopologyVersion,
		"applied": applied, "mode": decision.Mode, "observedAt": time.Now().UTC(),
	}, nil)
}
