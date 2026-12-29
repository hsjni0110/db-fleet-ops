package http

import (
	"context"
	"db-fleetops-agent/internal/infra/sqleditor"
	"fmt"
)

func (c *ControlPlaneClient) SQLEditorCommands(ctx context.Context) ([]sqleditor.Command, error) {
	var commands []sqleditor.Command
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/sql-editor/commands", c.agentID), map[string]string{"agentToken": c.agentToken}, &commands)
	return commands, err
}
func (c *ControlPlaneClient) ReportSQLEditor(ctx context.Context, id string, r sqleditor.Report) error {
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/sql-editor/%s/reports", c.agentID, id), struct {
		Token string `json:"agentToken"`
		sqleditor.Report
	}{c.agentToken, r}, nil)
}
