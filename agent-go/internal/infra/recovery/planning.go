package recovery

import (
	"context"
	"fmt"
	"strings"
	"time"
)

func catalog(m manifest) map[string]any {
	names := []string{}
	boundary := m.Backup.Position
	for _, log := range m.Logs {
		names = append(names, log.Name)
		boundary = Position{File: log.Name, Position: log.End}
	}
	// 이후 원본 변경을 승인 범위에 조용히 포함하지 않도록 마지막 확정 위치를 함께 기록한다.
	return map[string]any{"available": true, "backup": map[string]any{"jobId": m.Backup.JobID, "label": fmt.Sprintf("백업 #%d", m.Backup.JobID), "verification": "백업 검증 통과"}, "rangeFrom": m.Backup.CreatedAt, "rangeTo": m.CapturedAt, "sourceBoundary": boundary, "continuity": true, "logFile": strings.Join(names, ", "), "message": "담당 Agent 백업·binlog", "schema": m.Schema, "supportedPurposes": []string{"INSPECT", "RESUME_SERVICE"}}
}
func (r Runner) makePlan(ctx context.Context, req Request, m manifest) (map[string]any, error) {
	at, err := time.Parse(time.RFC3339Nano, req.IncidentAt)
	if err != nil {
		return nil, fmt.Errorf("복구 시각 형식 오류")
	}
	from, err := time.Parse(time.RFC3339Nano, m.Backup.CreatedAt)
	if err != nil {
		return nil, err
	}
	to, _ := time.Parse(time.RFC3339Nano, m.CapturedAt)
	if at.Before(from) || at.After(to) {
		return nil, fmt.Errorf("백업·binlog 복구 가능 구간 이탈")
	}
	logs, err := r.decode(ctx, m)
	if err != nil {
		return nil, err
	}
	p, err := Plan(PlanInput{Schema: req.Schema, Purpose: req.Purpose, At: req.IncidentAt, Excluded: req.Excluded, Tables: m.Backup.Tables, Logs: logs})
	if err != nil {
		return nil, err
	}
	for key, value := range catalog(m) {
		if key != "available" && key != "message" {
			p[key] = value
		}
	}
	p["archiveId"] = m.ID
	p["backupSource"] = req.Backup
	p["schema"] = m.Schema
	p["serverUuid"] = m.ServerUUID
	// 기술 검증을 업무 승인으로 간주하지 않습니다.
	for _, rule := range req.Backup.Rules {
		p["expectations"].(map[string]string)["rule:"+rule.Code] = "0"
	}
	if req.Purpose == "RESUME_SERVICE" && len(req.Backup.Rules) == 0 {
		p["blockers"] = append(p["blockers"].([]string), "서비스 전환 승인 기준 미등록 · 시점 데이터 조회 가능")
	}
	return p, nil
}
