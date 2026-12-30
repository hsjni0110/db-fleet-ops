package telemetry

import (
	"db-fleetops-agent/internal/port"
	"testing"
	"time"
)

func TestRatesPreserveUnknownAndReset(t *testing.T) {
	previous := sample{at: time.Now(), runtime: "container:start", cpu: 1e9, read: 100, write: 200, disk: true, selects: 100, uptime: 10, mysql: true}
	current := sample{at: previous.at.Add(5 * time.Second), runtime: previous.runtime, cpu: 3e9, read: 1124, write: 2248, disk: true, selects: 150, uptime: 15, mysql: true}
	var result port.NodeTelemetry
	applyRates(&result, current, previous, true)
	if result.CPUPercent == nil || *result.CPUPercent != 40 || *result.SelectPerSecond != 10 || *result.DiskReadBytesPerSecond != 204.8 {
		t.Fatalf("wrong rates: %+v", result)
	}
	for _, change := range []func(*sample){func(s *sample) { s.runtime = "restarted" }, func(s *sample) { s.at = s.at.Add(time.Minute) }} {
		changed := current
		change(&changed)
		result = port.NodeTelemetry{}
		applyRates(&result, changed, previous, true)
		if result.CPUPercent != nil || result.SelectPerSecond != nil || result.DiskReadBytesPerSecond != nil {
			t.Fatal("restart/gap must not produce rates")
		}
	}
	current.cpu = 0
	current.selects = 0
	current.read = 0
	current.write = 0
	result = port.NodeTelemetry{}
	applyRates(&result, current, previous, true)
	if result.CPUPercent != nil || result.SelectPerSecond != nil || result.DiskReadBytesPerSecond != nil {
		t.Fatal("reset counters must not produce negative rates")
	}
	current = previous
	current.at = previous.at.Add(5 * time.Second)
	result = port.NodeTelemetry{}
	applyRates(&result, current, previous, true)
	if result.CPUPercent == nil || *result.CPUPercent != 0 {
		t.Fatal("observed zero must remain zero")
	}
	current.disk = false
	result = port.NodeTelemetry{}
	applyRates(&result, current, previous, true)
	if result.DiskReadBytesPerSecond != nil {
		t.Fatal("unsupported disk stats must remain unknown")
	}
}

func TestCapacityAndUserReadRate(t *testing.T) {
	previous := sample{at: time.Now(), runtime: "same", cpu: 1e9, mysql: true, uptime: 10, userSelects: 100}
	current := sample{at: previous.at.Add(5 * time.Second), runtime: "same", cpu: 6e9, cpuCores: 2, mysql: true, uptime: 15, userSelects: 120}
	var result port.NodeTelemetry
	applyRates(&result, current, previous, true)
	if result.CPUCapacityPercent == nil || *result.CPUCapacityPercent != 50 || *result.UserSelectPerSecond != 4 {
		t.Fatalf("capacity normalized CPU and user reads: %+v", result)
	}
	current.userSelects = 0
	result = port.NodeTelemetry{}
	applyRates(&result, current, previous, true)
	if result.UserSelectPerSecond != nil {
		t.Fatal("reset user counter must remain unknown")
	}
}
