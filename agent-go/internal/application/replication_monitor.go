package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"sync"
	"time"
)

// ReplicationMonitor는 백업 Task와 별도 연결·타임아웃으로 각 사본을 관측한다.
type ReplicationMonitor struct {
	Targets       func(context.Context) ([]port.ReplicationTarget, error)
	Probe         func(context.Context, port.ReplicationTarget) port.ReplicationObservation
	Report        func(context.Context, port.ReplicationTarget, port.ReplicationObservation) (port.RoutingDecision, error)
	Apply         func(context.Context, port.RoutingDecision) error
	RoutingReport func(context.Context, port.RoutingDecision, bool) error
}

func (m *ReplicationMonitor) Run(ctx context.Context) {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		m.once(ctx)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (m *ReplicationMonitor) once(ctx context.Context) {
	fetch, finish := context.WithTimeout(ctx, 3*time.Second)
	targets, err := m.Targets(fetch)
	finish()
	if err != nil {
		return
	}
	// 호스트별 동시 관측 수를 제한해 DB·CPU 고갈을 방지한다.
	slots := make(chan struct{}, 4)
	var running sync.WaitGroup
	for _, target := range targets {
		select {
		case <-ctx.Done():
			running.Wait()
			return
		case slots <- struct{}{}:
		}
		running.Add(1)
		go func(target port.ReplicationTarget) {
			defer running.Done()
			defer func() { <-slots }()
			probe, stop := context.WithTimeout(ctx, 3*time.Second)
			observation := m.Probe(probe, target)
			stop()
			report, finish := context.WithTimeout(ctx, 3*time.Second)
			decision, err := m.Report(report, target, observation)
			finish()
			if err != nil || m.Apply == nil {
				return
			}
			apply, done := context.WithTimeout(ctx, 3*time.Second)
			defer done()
			applied := m.Apply(apply, decision) == nil
			if m.RoutingReport != nil {
				report, finish := context.WithTimeout(ctx, 3*time.Second)
				defer finish()
				m.RoutingReport(report, decision, applied)
			}
		}(target)
	}
	running.Wait()
}
