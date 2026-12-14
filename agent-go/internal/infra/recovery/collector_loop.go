package recovery

import (
	"context"
	"log"
	"time"
)

// 일반 Task의 백업 대기열과 분리하고 대상별 연결·실행 시간을 제한한다.
func (r Runner) CollectLoop(ctx context.Context, fetch func(context.Context) ([]Request, error), report func(context.Context, int64, any) error) {
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	for {
		request, stop := context.WithTimeout(ctx, 5*time.Second)
		targets, err := fetch(request)
		stop()
		if err != nil && ctx.Err() == nil {
			log.Print("protection_targets_unavailable")
		}
		for _, target := range targets {
			if ctx.Err() != nil {
				return
			}
			collect, end := context.WithTimeout(ctx, 30*time.Second)
			result, err := r.Collect(collect, target)
			end()
			var payload any = result
			if err != nil {
				if result.ArchiveID != "" {
					result.Warning = "신규 수집 중단 · 이전 확정 구간만 사용 가능"
					payload = result
				} else {
					payload = map[string]string{"error": "원본·저장소·Binlog 연속성 확인 필요"}
				}
			}
			send, finish := context.WithTimeout(ctx, 5*time.Second)
			err = report(send, target.Backup.TaskID, payload)
			finish()
			if err != nil && ctx.Err() == nil {
				log.Printf("protection_report_failed artifactId=%d", target.Backup.TaskID)
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
