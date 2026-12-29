package http

import (
	"context"
	"db-fleetops-agent/internal/infra/workload"
	"fmt"
)

// WorkloadCommands는 인증 토큰을 본문에만 넣어 독립 실행 명령을 조회한다.
func (c *ControlPlaneClient) WorkloadCommands(ctx context.Context) ([]workload.Command, error) {
	var commands []workload.Command
	err := c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/workloads/commands", c.agentID), map[string]string{"agentToken": c.agentToken}, &commands)
	return commands, err
}

// ReportWorkload는 재시작에도 단조 증가하는 보고 순번을 전송한다.
func (c *ControlPlaneClient) ReportWorkload(ctx context.Context, id string, r workload.Report) error {
	if r.Result == nil {
		r.Result = map[string]any{}
	}
	return c.postJSON(ctx, fmt.Sprintf("/internal/v1/agents/%d/workloads/%s/reports", c.agentID, id), struct {
		Token string `json:"agentToken"`
		workload.Report
	}{c.agentToken, r}, nil)
}
