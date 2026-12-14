package http

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"fmt"
)

func (c *ControlPlaneClient) ProtectionTargets(ctx context.Context) ([]recovery.Request, error) {
	var targets []recovery.Request
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/protection/targets", c.agentID), map[string]string{"agentToken": c.agentToken}, &targets)
	return targets, err
}
func (c *ControlPlaneClient) ReportProtection(ctx context.Context, id int64, collection any) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/protection/reports", c.agentID), map[string]any{"agentToken": c.agentToken, "artifactId": id, "collection": collection}, nil)
}
