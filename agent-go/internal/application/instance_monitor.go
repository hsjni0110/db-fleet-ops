package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"log"
	"time"
)

// InstanceMonitor는 일반 Task와 별도 컨텍스트에서 제한된 동시성으로 DB를 관측한다.
type InstanceMonitor struct {
	Source            port.ObservationSource
	Probe             port.InstanceProbe
	Interval, Timeout time.Duration
}

func (m *InstanceMonitor) Run(ctx context.Context) {
	ticker := time.NewTicker(m.Interval)
	defer ticker.Stop()
	for {
		m.collect(ctx)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
func (m *InstanceMonitor) collect(ctx context.Context) {
	fetch, cancel := context.WithTimeout(ctx, m.Timeout)
	targets, err := m.Source.ObservationTargets(fetch)
	cancel()
	if err != nil {
		if ctx.Err() == nil {
			log.Print("instance_observation_targets_unavailable")
		}
		return
	}
	// 연결은 관측마다 생성·종료하며 Task의 연결/프로세스와 공유하지 않는다.
	for _, target := range targets {
		if ctx.Err() != nil {
			return
		}
		probe, stop := context.WithTimeout(ctx, m.Timeout)
		at := time.Now().UTC()
		uuid, err := m.Probe.Probe(probe, target)
		stop()
		status := "UP"
		if err != nil {
			status = "DOWN"
			uuid = ""
		}
		report, end := context.WithTimeout(ctx, m.Timeout)
		err = m.Source.ReportObservation(report, port.InstanceObservation{DatabaseID: target.DatabaseID, TargetVersion: target.TargetVersion, ServerUUID: uuid, Status: status, ObservedAt: at})
		end()
		if err != nil && ctx.Err() == nil {
			log.Printf("instance_observation_report_failed databaseId=%d", target.DatabaseID)
		}
	}
}
