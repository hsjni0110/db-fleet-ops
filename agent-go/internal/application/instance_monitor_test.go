package application

import (
	"context"
	agenthttp "db-fleetops-agent/internal/infra/http"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"db-fleetops-agent/internal/port"
	agenttask "db-fleetops-agent/internal/task"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

type monitorSource struct{ reports atomic.Int32 }

func (s *monitorSource) ObservationTargets(context.Context) ([]port.ObservationTarget, error) {
	return []port.ObservationTarget{{DatabaseID: 1}}, nil
}
func (s *monitorSource) ReportObservation(context.Context, port.InstanceObservation) error {
	s.reports.Add(1)
	return nil
}

type monitorProbe struct{}

func (monitorProbe) Probe(context.Context, port.ObservationTarget) (string, error) {
	return "uuid", nil
}
func TestMonitorStopsIndependently(t *testing.T) {
	source := &monitorSource{}
	m := InstanceMonitor{Source: source, Probe: monitorProbe{}, Interval: 10 * time.Millisecond, Timeout: time.Second}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { m.Run(ctx); close(done) }()
	deadline := time.After(time.Second)
	for source.reports.Load() < 2 {
		select {
		case <-deadline:
			t.Fatal("독립 관측 없음")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("관측 종료 실패")
	}
}

func TestFoundationObservationDuringBackup(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("platformAcceptanceTest 전용")
	}
	client := agenthttp.NewControlPlaneClient(os.Getenv("FOUNDATION_API"))
	client.SetAgentIdentity(1, "unused")
	var identity struct {
		AgentID    int64  `json:"agentId"`
		AgentToken string `json:"agentToken"`
	}
	raw := os.Getenv("FOUNDATION_IDENTITY")
	if err := json.Unmarshal([]byte(raw), &identity); err != nil {
		t.Fatal(err)
	}
	client.SetAgentIdentity(identity.AgentID, identity.AgentToken)
	source := &countedSource{client: client}
	monitor := &InstanceMonitor{Source: source, Probe: agentmysql.InstanceProbe{}, Interval: time.Second, Timeout: 2 * time.Second}
	targets, err := client.ObservationTargets(context.Background())
	if err != nil || len(targets) != 1 {
		t.Fatalf("관측 대상 오류: %v", err)
	}
	bin := t.TempDir()
	for _, tool := range []string{"mysqldump", "mysqldump80"} {
		realDump, err := exec.LookPath(tool)
		if err != nil {
			t.Fatal(err)
		}
		script := "#!/bin/sh\nsleep 20\nexec " + realDump + " \"$@\"\n"
		if err := os.WriteFile(filepath.Join(bin, tool), []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	t.Setenv("PATH", bin+":"+os.Getenv("PATH"))
	parameters, _ := json.Marshal(targets[0])
	dispatcher := &blockingBackup{started: make(chan struct{}), finished: make(chan error, 1), handler: agenttask.NewMySQLBackupHandler(t.TempDir(), false)}
	tasks := &fakeTaskPort{task: &port.Task{TaskID: 1, TaskType: "MYSQL_LOGICAL_BACKUP", ExecutionAttempt: 1, ParametersJSON: string(parameters)}}
	service := NewAgentService(nil, &fakeHeartbeatPort{}, tasks, &fakeLinuxInfoPort{}, dispatcher, nil, nil)
	service.Monitor = monitor
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- service.Run(ctx, time.Second, time.Hour, time.Hour, time.Hour) }()
	select {
	case <-dispatcher.started:
	case <-time.After(time.Second):
		cancel()
		t.Fatal("백업 시작 실패")
	}
	select {
	case err := <-dispatcher.finished:
		if err != nil {
			cancel()
			t.Fatal(err)
		}
	case <-time.After(35 * time.Second):
		cancel()
		t.Fatal("백업 완료 timeout")
	}
	reports := source.reports.Load()
	cancel()
	select {
	case <-done:
	case <-time.After(4 * time.Second):
		t.Fatal("독립 루프 종료 실패")
	}
	if reports < 10 {
		t.Fatalf("20초 백업 중 관측 부족: %d", reports)
	}
	t.Logf("backupBlockedSeconds=20 observations=%d", reports)
}

type blockingBackup struct {
	started  chan struct{}
	finished chan error
	handler  *agenttask.MySQLBackupHandler
}

func (b *blockingBackup) Dispatch(ctx context.Context, task port.Task) (string, error) {
	close(b.started)
	result, err := b.handler.Handle(ctx, task)
	b.finished <- err
	return result, err
}

type countedSource struct {
	client  *agenthttp.ControlPlaneClient
	reports atomic.Int32
}

func (s *countedSource) ObservationTargets(ctx context.Context) ([]port.ObservationTarget, error) {
	return s.client.ObservationTargets(ctx)
}
func (s *countedSource) ReportObservation(ctx context.Context, o port.InstanceObservation) error {
	err := s.client.ReportObservation(ctx, o)
	if err == nil && o.Status == "UP" {
		s.reports.Add(1)
	}
	return err
}
