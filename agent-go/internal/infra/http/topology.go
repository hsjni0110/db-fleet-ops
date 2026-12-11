package http

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
)

func (c *ControlPlaneClient) BindHost(ctx context.Context, daemon string) (string, error) {
	var response struct {
		HostID string `json:"hostId"`
	}
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/topology/host", c.agentID), map[string]string{"agentToken": c.agentToken, "daemonIdentity": daemon}, &response)
	return response.HostID, err
}
func (c *ControlPlaneClient) ObservationTargets(ctx context.Context) ([]port.ObservationTarget, error) {
	var targets []port.ObservationTarget
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/topology/targets", c.agentID), map[string]string{"agentToken": c.agentToken}, &targets)
	return targets, err
}
func (c *ControlPlaneClient) ReportObservation(ctx context.Context, o port.InstanceObservation) error {
	request := struct {
		port.InstanceObservation
		AgentToken string `json:"agentToken"`
	}{o, c.agentToken}
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/topology/observations", c.agentID), request, nil)
}
