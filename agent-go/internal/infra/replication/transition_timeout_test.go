package replication

import (
	"context"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestWritePauseTimeoutLeavesActualDatabaseFencedForInspection(t *testing.T) {
	db, source, _ := sourceFixture(t)
	handler := TransitionHandler{Directory: t.TempDir()}
	result := TransitionResult{TransitionID: source.InstanceID, Stages: map[string]time.Time{}}
	started := time.Now()
	err := handler.withWritePauseBudget(context.Background(), &result, func(ctx context.Context) error {
		if err := rootSQL(ctx, source.RuntimeID, strings.NewReader("SET GLOBAL super_read_only=ON;")); err != nil {
			return err
		}
		// 실제 SQL 응답 지연이 남은 전환 예산을 소진하는 상황이다.
		if err := rootSQL(ctx, source.RuntimeID, strings.NewReader("SELECT SLEEP(40);")); err != nil {
			return err
		}
		return rootSQL(ctx, source.RuntimeID, strings.NewReader("SET GLOBAL super_read_only=OFF; SET GLOBAL read_only=OFF;"))
	})
	if err == nil || time.Since(started) < 29*time.Second || time.Since(started) > 32*time.Second {
		t.Fatalf("실제 SQL 대기가 전체 예산으로 중단되지 않음: %v, %s", err, time.Since(started))
	}
	var fenced bool
	if err := db.QueryRow("SELECT @@GLOBAL.super_read_only").Scan(&fenced); err != nil || !fenced {
		t.Fatalf("시간 초과 후 기존 DB 쓰기를 자동 재개함: %v %v", fenced, err)
	}
	if result.Verified || result.ServiceRestored || !result.MutationStarted {
		t.Fatalf("시간 초과를 복구 완료로 보고함: %+v", result)
	}
}

func TestHungServerCannotHoldTransitionStateProbeIndefinitely(t *testing.T) {
	_, source, _ := sourceFixture(t)
	if err := exec.Command("docker", "kill", "--signal=STOP", source.RuntimeID).Run(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { exec.Command("docker", "kill", "--signal=CONT", source.RuntimeID).Run() })
	// 호출자의 긴 실행 제한과 별개로 관측 쿼리 자체의 제한을 확인한다.
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	started := time.Now()
	if _, err := transitionState(ctx, source.RuntimeID); err == nil {
		t.Fatal("정지한 MySQL의 실제 상태를 확인한 것으로 처리")
	}
	if elapsed := time.Since(started); elapsed >= 4*time.Second {
		t.Fatalf("상태 확인에 독립된 제한 시간이 없음: %s", elapsed)
	}
}
