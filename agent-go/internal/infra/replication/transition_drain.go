package replication

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"
)

const maximumWriteDrain = 30 * time.Second
const writeDrainPollInterval = 200 * time.Millisecond

var ErrWriteDrainTimeout = errors.New("기존 쓰기 트랜잭션 대기 시간 초과 · 전환 중단")

// 대기 중에는 업무 연결 종료나 SQL 변경을 하지 않는다. 이후 쓰기 차단·최종 GTID 검증은 별도 단계다.
func waitForWriteTransactions(ctx context.Context, container string) error {
	deadline, cancel := context.WithTimeout(ctx, maximumWriteDrain)
	defer cancel()
	ticker := time.NewTicker(writeDrainPollInterval)
	defer ticker.Stop()
	for {
		attempt, stop := context.WithTimeout(deadline, time.Second)
		command := rootCommand(attempt, container, "mysql", "--batch", "--skip-column-names", "--skip-reconnect")
		command.Stdin = strings.NewReader("SELECT COUNT(*) FROM information_schema.innodb_trx WHERE trx_is_read_only=0;")
		output, err := command.Output()
		stop()
		if deadline.Err() != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return ErrWriteDrainTimeout
		}
		if err != nil {
			return fmt.Errorf("기존 쓰기 트랜잭션 조회 실패 · 전환 중단")
		}
		count, err := strconv.Atoi(strings.TrimSpace(string(output)))
		if err != nil || count < 0 {
			return fmt.Errorf("기존 쓰기 트랜잭션 수 미확인 · 전환 중단")
		}
		if count == 0 {
			return nil
		}
		select {
		case <-deadline.Done():
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return ErrWriteDrainTimeout
		case <-ticker.C:
		}
	}
}
