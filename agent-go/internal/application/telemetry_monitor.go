package application

import (
	"context"
	"db-fleetops-agent/internal/port"
	"sync"
	"time"
)

// TelemetryMonitor는 HA 제어 루프와 독립적으로 부하를 수집한다. 느린 노드는 최대 3초만 기다린다.
type TelemetryMonitor struct {
	Targets func(context.Context) ([]port.TelemetryTarget, error)
	Probe   func(context.Context, port.TelemetryTarget) port.NodeTelemetry
	Report  func(context.Context, port.NodeTelemetry) error
}

func (m *TelemetryMonitor) Run(ctx context.Context) {
	ticker := time.NewTicker(5 * time.Second)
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
func (m *TelemetryMonitor) collect(ctx context.Context) {
	fetch, cancel := context.WithTimeout(ctx, 3*time.Second)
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
		go func(t port.TelemetryTarget) {
			defer pending.Done()
			defer func() { <-slots }()
			probe, stop := context.WithTimeout(ctx, 3*time.Second)
			result := m.Probe(probe, t)
			stop()
			report, done := context.WithTimeout(ctx, 2*time.Second)
			defer done()
			_ = m.Report(report, result)
		}(target)
	}
	pending.Wait()
}
