package replication

import (
	"context"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// 재시작 시 실제 상태만 조회한다. 승격·라우팅·업무 쓰기를 재실행하지 않는다.
func (h *TransitionHandler) Reconcile(ctx context.Context, task port.Task) (string, bool) {
	var r transitionRequest
	if h.Runtime == nil || json.Unmarshal([]byte(task.ParametersJSON), &r) != nil || !serverUUIDPattern.MatchString(r.TransitionID) ||
		!serverUUIDPattern.MatchString(r.ClusterID) || !schemaNamePattern.MatchString(r.DatabaseName) {
		return "", false
	}
	result := TransitionResult{TransitionID: r.TransitionID, SourceUUID: r.SourceUUID, TargetUUID: r.TargetUUID, MutationStarted: true, Stages: map[string]time.Time{}}
	raw, err := os.ReadFile(filepath.Join(h.Directory, "transitions", r.TransitionID+".json"))
	var saved TransitionResult
	if err == nil && json.Unmarshal(raw, &saved) == nil && saved.TransitionID == r.TransitionID && saved.SourceUUID == r.SourceUUID && saved.TargetUUID == r.TargetUUID {
		result = saved
		if saved.TargetRuntimeID != "" {
			r.Target.RuntimeID = saved.TargetRuntimeID
		}
		if saved.SourceRuntimeID != "" {
			r.Source.RuntimeID = saved.SourceRuntimeID
		}
	}
	result.Verified = false
	result.ServiceRestored = false
	result.MutationStarted = true
	result.Reason = "중단된 전환 · 완료 근거 부족 · 추가 변경 없이 실제 상태 점검 필요"
	checkCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	fenced := h.inspectFence(checkCtx, r.Source) == nil
	result.Fenced = fenced
	target, inspectErr := h.Runtime.Inspect(checkCtx, r.Target)
	if inspectErr == nil && target.State == "running" {
		state, stateErr := transitionState(checkCtx, r.Target.RuntimeID)
		started, committed := result.Stages["WRITE_PAUSE_STARTED"], result.Stages["SERVICE_COMMITTED"]
		completeProof := !started.IsZero() && !committed.Before(started) && committed.Sub(started) <= MaximumWritePause && !committed.After(time.Now())
		dataProof := transitionDataProof(r, result)
		if r.Intent == "PITR_CUTOVER" {
			strategy, strategyErr := transitionStrategy(r)
			dataProof = strategyErr == nil && strategy == "LOSSLESS" && (result.Strategy == "" || result.Strategy == "LOSSLESS") && !result.DataLossPossible && result.PitrVerified && r.Recovery != nil && committed.Before(r.Recovery.ApprovalExpiresAt)
		}
		if fenced && stateErr == nil && state.UUID == r.TargetUUID && !state.ReadOnly && !state.SuperReadOnly && completeProof && dataProof && existingServiceCommit(checkCtx, r) == nil {
			result.Verified = true
			result.ServiceRestored = true
			result.Reason = "영속 완료 근거와 실제 차단·접속·기존 commit 재대조 완료 · 명령 재실행 없음"
		}
	}
	if result.Stages == nil {
		result.Stages = map[string]time.Time{}
	}
	result.Stages["RECONCILED"] = time.Now().UTC()
	payload, err := json.Marshal(result)
	return string(payload), err == nil
}

func (h *TransitionHandler) inspectFence(ctx context.Context, source port.InstanceRef) error {
	if h.Runtime == nil || source.HostID != h.HostID || source.CommandID == "" {
		return fmt.Errorf("차단 소유권 미확인")
	}
	actual, err := h.Runtime.Inspect(ctx, source)
	if err != nil || actual.State != "exited" {
		return fmt.Errorf("원본 중지 미확인")
	}
	policy, err := exec.CommandContext(ctx, "docker", "inspect", "--format", "{{.HostConfig.RestartPolicy.Name}}", actual.RuntimeID).Output()
	if err != nil || strings.TrimSpace(string(policy)) != "no" {
		return fmt.Errorf("재시작 차단 미확인")
	}
	attempt, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	if rootSQL(attempt, actual.RuntimeID, strings.NewReader("SELECT 1;")) == nil {
		return fmt.Errorf("중지 원본 SQL 접근 가능")
	}
	return nil
}

// 이미 커밋한 전용 검증 행을 조회한다. 새 검증 행을 쓰지 않는다.
func existingServiceCommit(ctx context.Context, r transitionRequest) error {
	query := "SELECT @@server_uuid,COUNT(*) FROM " + identifier(r.DatabaseName) + ".fleetops_ha_probe WHERE request_id=" + sqlLiteral(r.TransitionID) + ";"
	command := exec.CommandContext(ctx, "docker", "exec", r.Target.RuntimeID, "sh", "-c", `export MYSQL_PWD="$(cat /run/fleetops-root)"; exec "$@"`, "fleetops", "mysql", "--protocol=TCP", "-hfleetops-proxy-"+r.ClusterID, "-ufleetops_admin", "--connect-timeout=2", "--batch", "--skip-column-names", "-e", query)
	output, err := command.Output()
	if err != nil || strings.TrimSpace(string(output)) != r.TargetUUID+"\t1" {
		return fmt.Errorf("기존 서비스 commit과 현재 접속 대상 미확인")
	}
	return nil
}
