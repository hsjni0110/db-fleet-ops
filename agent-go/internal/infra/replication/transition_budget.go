package replication

import (
	"context"
	"fmt"
)

// 첫 쓰기 차단 시도부터 서비스 commit 검증까지 하나의 기한을 공유한다.
// 기한 만료는 외부 명령의 취소를 보장하지 않으므로 원복하거나 완료로 판정하지 않는다.
func (h *TransitionHandler) withWritePauseBudget(ctx context.Context, result *TransitionResult, cutover func(context.Context) error) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, MaximumWritePause)
	defer cancel()
	result.MutationStarted = true
	if err := h.record(result, "WRITE_PAUSE_STARTED"); err != nil {
		return err
	}
	err := cutover(ctx)
	if ctx.Err() == nil {
		return err
	}
	result.ServiceRestored, result.Verified = false, false
	result.Reason = "쓰기 중단 실행 기한 초과 또는 취소 · 추가 전환 중단 · 자동 원복 없이 실제 상태 점검 필요"
	if recordErr := h.record(result, "WRITE_PAUSE_BUDGET_EXCEEDED"); recordErr != nil {
		return fmt.Errorf("%s · 종료 근거 저장 실패: %w", result.Reason, recordErr)
	}
	return fmt.Errorf("%s: %w", result.Reason, ctx.Err())
}
