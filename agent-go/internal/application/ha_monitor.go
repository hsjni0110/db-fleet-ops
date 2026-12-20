package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"sync"
	"time"
)

// HA 관측은 백업 Task와 별도 실행하며 호스트별 최대 네 개만 동시에 요청한다.
type HAMonitor struct {
	Targets func(context.Context) ([]port.HAObservationTarget, error)
	Probe   func(context.Context, port.HAObservationTarget) port.HAObservation
	Report  func(context.Context, port.HAObservation) error
}

func (m *HAMonitor) Run(ctx context.Context) {
	ticker := time.NewTicker(time.Second)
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

func (m *HAMonitor) collect(ctx context.Context) {
	fetch, cancel := context.WithTimeout(ctx, time.Second)
	targets, err := m.Targets(fetch)
	cancel()
	if err != nil {
		return
	}
	var pending sync.WaitGroup
	slots := make(chan struct{}, 4)
	for _, target := range targets {
		select {
		case <-ctx.Done():
			pending.Wait()
			return
		case slots <- struct{}{}:
		}
		pending.Add(1)
		go func(target port.HAObservationTarget) {
			defer pending.Done()
			defer func() { <-slots }()
			if target.TimeoutMillis < 1 || target.TimeoutMillis > 10000 {
				return
			}
			probe, stop := context.WithTimeout(ctx, time.Duration(target.TimeoutMillis)*time.Millisecond)
			observation := m.Probe(probe, target)
			stop()
			report, finish := context.WithTimeout(ctx, time.Second)
			defer finish()
			m.Report(report, observation)
		}(target)
	}
	pending.Wait()
}
