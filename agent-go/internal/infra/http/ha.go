package http

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
)

func (c *ControlPlaneClient) HATargets(ctx context.Context) ([]port.HAObservationTarget, error) {
	var targets []port.HAObservationTarget
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/ha/targets", c.agentID), map[string]string{"agentToken": c.agentToken}, &targets)
	return targets, err
}

func (c *ControlPlaneClient) ReportHA(ctx context.Context, observation port.HAObservation) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/ha/observations", c.agentID), map[string]any{"agentToken": c.agentToken, "observation": observation}, nil)
}

func (c *ControlPlaneClient) AuthorizeTransition(ctx context.Context, task port.Task) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/ha/authorize", c.agentID), map[string]any{"agentToken": c.agentToken, "taskId": task.TaskID, "executionAttempt": task.ExecutionAttempt}, nil)
}
