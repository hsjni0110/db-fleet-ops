package replication

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"fmt"
	"time"
)

const (
	MaximumWritePause      = 30 * time.Second
	lockAcquisitionTimeout = 5 * time.Second
	seedWorkTimeout        = 23 * time.Second
	lockIdleTimeoutSeconds = 24
	lockWaitTimeoutSeconds = 4
)

// WithWritePause는 전용 세션의 전역 읽기 잠금 동안만 seed 작업을 실행한다.
// 영구 read_only 설정을 바꾸지 않는다. Agent가 종료되어도 서버의 idle 만료로 잠금이 풀린다.
func WithWritePause(ctx context.Context, db *sql.DB, work func(context.Context) error) (result error) {
	pauseCtx, cancel := context.WithTimeout(ctx, MaximumWritePause)
	defer cancel()
	acquireCtx, stopAcquire := context.WithTimeout(pauseCtx, lockAcquisitionTimeout)
	defer stopAcquire()
	conn, err := db.Conn(acquireCtx)
	if err != nil {
		return fmt.Errorf("쓰기 중지 세션 연결 실패: %w", err)
	}
	defer conn.Close()
	// 커넥션 풀에 잠금 세션을 반환하지 않고 물리 연결을 폐기한다.
	defer conn.Raw(func(any) error { return driver.ErrBadConn })
	if _, err = conn.ExecContext(acquireCtx, fmt.Sprintf("SET SESSION wait_timeout=%d, lock_wait_timeout=%d", lockIdleTimeoutSeconds, lockWaitTimeoutSeconds)); err != nil {
		return fmt.Errorf("쓰기 중지 세션 제한 설정 실패: %w", err)
	}
	if _, err = conn.ExecContext(acquireCtx, "FLUSH TABLES WITH READ LOCK"); err != nil {
		return fmt.Errorf("쓰기 중지 잠금 획득 실패: %w", err)
	}
	defer func() {
		unlockCtx, finish := context.WithTimeout(context.Background(), time.Second)
		defer finish()
		if _, err := conn.ExecContext(unlockCtx, "UNLOCK TABLES"); err != nil {
			result = errors.Join(result, fmt.Errorf("쓰기 중지 해제 확인 실패: %w", err))
		}
	}()
	// 잠금 세션에는 추가 쿼리를 보내지 않아 서버 idle 만료 시간을 연장하지 않는다.
	workCtx, finishWork := context.WithTimeout(pauseCtx, seedWorkTimeout)
	defer finishWork()
	result = work(workCtx)
	if workCtx.Err() != nil {
		result = errors.Join(result, fmt.Errorf("쓰기 중지 허용 시간 초과: %w", workCtx.Err()))
	}
	return result
}
