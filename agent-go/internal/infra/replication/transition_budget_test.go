package replication

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestWritePauseBudgetIsSharedAndNeverUndoesCompletedChanges(t *testing.T) {
	handler := TransitionHandler{Directory: t.TempDir()}
	result := TransitionResult{TransitionID: "11111111-1111-4111-8111-111111111111", Stages: map[string]time.Time{}}
	marker := filepath.Join(handler.Directory, "already-applied")
	started := time.Now()
	err := handler.withWritePauseBudget(context.Background(), &result, func(ctx context.Context) error {
		// 첫 단계에서 소비한 시간은 다음 단계의 예산에서 제외되어야 한다.
		select {
		case <-time.After(20 * time.Second):
		case <-ctx.Done():
			return ctx.Err()
		}
		if err := os.WriteFile(marker, []byte("유지해야 하는 변경"), 0600); err != nil {
			return err
		}
		select {
		case <-time.After(20 * time.Second):
			result.ServiceRestored = true
			return nil
		case <-ctx.Done():
			return ctx.Err()
		}
	})
	if err == nil || time.Since(started) > 32*time.Second || time.Since(started) < 29*time.Second {
		t.Fatalf("전체 30초 예산으로 종료되지 않음: %v, %s", err, time.Since(started))
	}
	if _, err := os.Stat(marker); err != nil {
		t.Fatalf("이미 적용된 변경을 자동 원복함: %v", err)
	}
	if result.ServiceRestored || result.Verified || !result.MutationStarted {
		t.Fatalf("시간 초과를 안전한 전환 완료로 판정함: %+v", result)
	}
	raw, err := os.ReadFile(filepath.Join(handler.Directory, "transitions", result.TransitionID+".json"))
	if err != nil {
		t.Fatal(err)
	}
	var saved TransitionResult
	if err := json.Unmarshal(raw, &saved); err != nil {
		t.Fatal(err)
	}
	if saved.Stages["WRITE_PAUSE_STARTED"].IsZero() || saved.Stages["WRITE_PAUSE_BUDGET_EXCEEDED"].IsZero() || saved.Reason == "" {
		t.Fatalf("시간 초과와 실제 점검 필요 근거가 영속화되지 않음: %+v", saved)
	}
}

func TestExpiredCallerCannotStartWritePause(t *testing.T) {
	handler := TransitionHandler{Directory: t.TempDir()}
	result := TransitionResult{TransitionID: "11111111-1111-4111-8111-111111111111", Stages: map[string]time.Time{}}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	called := false
	err := handler.withWritePauseBudget(ctx, &result, func(context.Context) error {
		called = true
		return nil
	})
	if err == nil || called || result.MutationStarted {
		t.Fatal("이미 취소된 전환에서 쓰기 중단을 시작함")
	}
}
