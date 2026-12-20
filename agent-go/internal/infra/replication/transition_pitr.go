package replication

import (
	"context"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

// PITR은 승인된 과거 상태를 유지한다. 원본의 최신 GTID를 replay하거나 복제 연결하지 않는다.
func (h *TransitionHandler) pitrCutover(ctx context.Context, task port.Task, r transitionRequest, result *TransitionResult) error {
	a := r.Recovery
	if a == nil || a.CandidateID != r.Target.InstanceID || a.Schema != r.DatabaseName ||
		a.Backup.ServerVersion != "8.4.13" || !sha256Pattern.MatchString(a.ApprovedFingerprint) ||
		!time.Now().Before(a.ApprovalExpiresAt) || a.Plan["serverUuid"] != r.SourceUUID {
		return fmt.Errorf("PITR 승인 대상·원본·범위·유효기한 불일치")
	}
	state, err := transitionState(ctx, r.Source.RuntimeID)
	if err != nil || state.UUID != r.SourceUUID || state.ReadOnly || state.SuperReadOnly {
		return fmt.Errorf("PITR 원본 신원·쓰기 상태 미확인")
	}
	if err = h.verifyPitrScope(ctx, r); err != nil {
		return err
	}
	if _, err = recovery.VerifyCutoverCandidate(ctx, r.Target.RuntimeID, a.Request, a.ApprovedFingerprint); err != nil {
		return err
	}
	if err = validateSourceObjects(ctx, r.Source.RuntimeID); err != nil {
		return err
	}
	if err = validateServiceAccounts(ctx, r, r.DatabaseName); err != nil {
		return err
	}
	if err = requireApprovedBoundary(ctx, r); err != nil {
		return err
	}
	if err = waitForWriteTransactions(ctx, r.Source.RuntimeID); err != nil {
		return err
	}
	if err = h.Authorize(ctx, task); err != nil {
		return fmt.Errorf("변경 직전 PITR 승인 취소 또는 만료")
	}
	return h.withWritePauseBudget(ctx, result, func(ctx context.Context) error {
		attempt, cancel := context.WithTimeout(ctx, 3*time.Second)
		rootSQL(attempt, r.Source.RuntimeID, strings.NewReader("SET SESSION lock_wait_timeout=1; SET PERSIST super_read_only=ON;"))
		cancel()
		source, err := transitionState(ctx, r.Source.RuntimeID)
		if err != nil || source.UUID != r.SourceUUID || !source.SuperReadOnly || !source.ReadOnly {
			return fmt.Errorf("PITR 원본 쓰기 차단 미확인")
		}
		result.FinalGTID = source.GTID
		if err = requireApprovedBoundary(ctx, r); err != nil {
			return err
		}
		if err = h.verifyPitrScope(ctx, r); err != nil {
			return err
		}
		if _, err = recovery.VerifyCutoverCandidate(ctx, r.Target.RuntimeID, a.Request, a.ApprovedFingerprint); err != nil {
			return err
		}
		if !time.Now().Before(a.ApprovalExpiresAt) {
			return fmt.Errorf("PITR 승인 만료 · 전환 중단")
		}
		if err = h.fence(ctx, r.Source); err != nil {
			return err
		}
		result.Fenced = true
		if err = h.record(result, "SOURCE_FENCED"); err != nil {
			return err
		}
		// 인증을 먼저 준비한다. 실패하면 격리된 후보를 그대로 보존한다.
		if err = recovery.PrepareCutoverCredentials(ctx, r.Target.RuntimeID, a.Schema, r.Password); err != nil {
			return err
		}
		if _, err = recovery.VerifyCutoverCandidate(ctx, r.Target.RuntimeID, a.Request, a.ApprovedFingerprint); err != nil {
			return err
		}
		if err = exec.CommandContext(ctx, "docker", "network", "disconnect", "none", r.Target.RuntimeID).Run(); err != nil {
			return fmt.Errorf("복구본 격리 네트워크 변경 실패")
		}
		if err = exec.CommandContext(ctx, "docker", "network", "connect", "--alias", "fleetops-db-"+r.Target.InstanceID, h.Router.Network, r.Target.RuntimeID).Run(); err != nil {
			return fmt.Errorf("인증된 복구본의 관리 네트워크 연결 실패")
		}
		if err = exec.CommandContext(ctx, "docker", "rename", r.Target.RuntimeID, "fleetops-db-"+r.Target.InstanceID).Run(); err != nil {
			return fmt.Errorf("복구본 서비스 이름 연결 실패")
		}
		result.PitrVerified = true
		if err = h.record(result, "PITR_APPROVAL_VERIFIED"); err != nil {
			return err
		}
		if !time.Now().Before(a.ApprovalExpiresAt) {
			return fmt.Errorf("PITR 승인 만료 · 승격 중단")
		}
		if err = h.Authorize(ctx, task); err != nil {
			return fmt.Errorf("승격 직전 PITR 승인 변경 · 추가 전환 중단")
		}
		return h.activate(ctx, r, result)
	})
}

func requireApprovedBoundary(ctx context.Context, r transitionRequest) error {
	var approved recovery.Position
	raw, err := json.Marshal(r.Recovery.Plan["sourceBoundary"])
	if err != nil || json.Unmarshal(raw, &approved) != nil || approved.File == "" || approved.Position < 4 {
		return fmt.Errorf("승인된 최종 제외 범위 위치 없음 · 새 복구 계획 필요")
	}
	rows, err := accountRows(ctx, r.Source.RuntimeID, "SHOW BINARY LOG STATUS;")
	if err != nil || len(rows) == 0 {
		return fmt.Errorf("원본의 최종 제외 범위 미확인")
	}
	// SHOW 결과는 한 행이지만 마지막 GTID 필드에는 UUID별 줄바꿈이 들어갈 수 있다.
	// 승인 경계인 첫 두 필드(파일·위치)만 비교한다.
	columns := strings.Split(rows[0], "\t")
	if len(columns) < 2 || columns[0] != approved.File || columns[1] != strconv.Itoa(approved.Position) {
		return fmt.Errorf("승인 이후 원본 변경 · 제외 범위를 다시 확인하고 새 계획으로 승인 필요")
	}
	return nil
}

func (h *TransitionHandler) verifyPitrScope(ctx context.Context, r transitionRequest) error {
	rows, err := accountRows(ctx, r.Source.RuntimeID, "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY schema_name;")
	if err != nil || len(rows) != 1 || rows[0] != r.DatabaseName {
		return fmt.Errorf("부분 스키마 복구본으로 전체 서비스를 교체할 수 없습니다")
	}
	tables, err := accountRows(ctx, r.Source.RuntimeID, "SHOW FULL TABLES FROM "+identifier(r.DatabaseName)+";")
	if err != nil || len(tables) != len(r.Recovery.Backup.Tables) {
		return fmt.Errorf("원본 전체 테이블과 승인된 복구 범위 불일치")
	}
	for _, row := range tables {
		fields := strings.Split(row, "\t")
		if len(fields) != 2 || fields[1] != "BASE TABLE" {
			return fmt.Errorf("지원하지 않는 서비스 객체 범위")
		}
		if _, exists := r.Recovery.Backup.Tables[fields[0]]; !exists {
			return fmt.Errorf("승인 범위 밖의 서비스 테이블")
		}
	}
	return nil
}
