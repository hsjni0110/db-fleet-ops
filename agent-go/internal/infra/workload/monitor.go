package workload

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// Client은 일반 작업 lease와 독립된 workload 명령·보고 통신이다.
type Client interface {
	WorkloadCommands(context.Context) ([]Command, error)
	ReportWorkload(context.Context, string, Report) error
}

// Monitor은 영속 marker를 사용하여 관측된 실행의 재실행을 금지한다.
type Monitor struct {
	Client    Client
	Runtime   Runtime
	Directory string
}
type marker struct {
	ID             string `json:"id"`
	HostID         string `json:"hostId"`
	ClusterID      string `json:"clusterId"`
	Acknowledged   bool   `json:"acknowledged"`
	CleanupPending bool   `json:"cleanupPending"`
	Sequence       int64  `json:"sequence"`
	Report         Report `json:"report"`
}

// Run은 일반 작업 lease와 독립적으로 실행 상태를 복구하고 보고한다.
func (m *Monitor) Run(ctx context.Context) {
	if os.MkdirAll(m.Directory, 0700) != nil {
		return
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		m.Poll(ctx)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// Poll은 최대 10개 실행을 병렬 관측하여 결과 회수 지연을 제한한다.
func (m *Monitor) Poll(ctx context.Context) {
	// 활성 결과를 먼저 회수하고 오래된 정리는 관측 뒤에만 시도한다.
	defer m.retryCleanup(ctx)
	commands, err := m.Client.WorkloadCommands(ctx)
	if err != nil {
		return
	}
	var wg sync.WaitGroup
	seen := map[string]bool{}
	for _, c := range commands {
		if ctx.Err() != nil {
			break
		}
		if seen[c.ID] {
			continue
		}
		if len(seen) >= 10 {
			break
		}
		seen[c.ID] = true
		wg.Add(1)
		go func(c Command) { defer wg.Done(); m.process(ctx, c) }(c)
	}
	wg.Wait()
}
func (m *Monitor) process(ctx context.Context, c Command) {
	if !safeID.MatchString(c.ID) {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	path := filepath.Join(m.Directory, c.ID+".json")
	var saved marker
	data, err := os.ReadFile(path)
	fresh := os.IsNotExist(err)
	if err != nil && !fresh {
		return
	}
	if !fresh && json.Unmarshal(data, &saved) != nil {
		return
	}
	if saved.Acknowledged {
		m.cleanup(ctx, path, &saved)
		return
	}
	saved.ID = c.ID
	saved.HostID = c.HostID
	saved.ClusterID = c.ClusterID
	if c.LastSequence > saved.Sequence {
		saved.Sequence = c.LastSequence
	}
	// 실행 전 관측 사실을 fsync하므로 재시작 뒤에는 절대로 Start를 다시 호출하지 않는다.
	if fresh {
		saved.Report = Report{State: "REQUIRES_INSPECTION", Reason: "runner execution not confirmed"}
		if atomicJSON(path, saved) != nil {
			return
		}
		if c.State == "QUEUED" && !c.StopRequested && time.Now().Before(c.Deadline) {
			_ = m.Runtime.Start(ctx, c)
		}
	}
	exists, running, result, qerr := m.Runtime.Query(ctx, c)
	report := saved.Report
	if qerr != nil {
		report.State = "REQUIRES_INSPECTION"
		report.Reason = "runner status unavailable"
		report.RuntimeStopped = false
	} else if !exists {
		report.State = "REQUIRES_INSPECTION"
		report.Reason = "runner absent; replay prohibited"
		report.RuntimeStopped = true
	} else {
		if result != nil {
			report = *result
		}
		terminal := report.State == "SUCCEEDED" || report.State == "FAILED" || report.State == "STOPPED" || report.State == "REQUIRES_INSPECTION" && result != nil
		if running && (c.StopRequested || time.Now().After(c.Deadline) || terminal) {
			// 최종 결과는 tmpfs 종료 전에 반드시 로컬에 보관한다.
			saved.Report = report
			if atomicJSON(path, saved) != nil {
				return
			}
			stopCommand := c
			stopCommand.State = "RUNNING"
			if terminal {
				stopCommand.State = report.State
			}
			if m.Runtime.Stop(ctx, stopCommand) == nil {
				_, running, _, qerr = m.Runtime.Query(ctx, c)
			} else {
				qerr = context.DeadlineExceeded
			}
		}
		report.RuntimeStopped = qerr == nil && !running
		if qerr != nil {
			report.State = "REQUIRES_INSPECTION"
			report.Reason = "runner stop unconfirmed"
		} else if running {
			report.State = "RUNNING"
			report.Reason = ""
		} else if !terminal {
			report.State = "REQUIRES_INSPECTION"
			report.Reason = "runner stopped without final result"
		}
	}
	if report.Result == nil {
		report.Result = map[string]any{}
	}
	saved.Sequence++
	report.Sequence = saved.Sequence
	saved.Report = report
	if atomicJSON(path, saved) != nil {
		return
	}
	if m.Client.ReportWorkload(ctx, c.ID, report) == nil && report.RuntimeStopped {
		saved.Acknowledged = true
		saved.CleanupPending = true
		if atomicJSON(path, saved) == nil {
			m.cleanup(ctx, path, &saved)
		}
	}
}

// ACK 뒤 정리는 명령 목록에서 사라진 실행도 영속 marker를 통해 재시도한다.
func (m *Monitor) retryCleanup(ctx context.Context) {
	// 컨테이너별 제한의 합이 결과 보존 시간을 소진하지 않도록 전체 예산을 둔다.
	ctx, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	dir, err := os.Open(m.Directory)
	if err != nil {
		return
	}
	defer dir.Close()
	attempted := 0
	for ctx.Err() == nil {
		entries, err := dir.ReadDir(100)
		if err != nil && err != io.EOF {
			return
		}
		for _, entry := range entries {
			if ctx.Err() != nil {
				return
			}
			if entry.IsDir() || filepath.Ext(entry.Name()) != ".json" {
				continue
			}
			path := filepath.Join(m.Directory, entry.Name())
			data, e := os.ReadFile(path)
			if e != nil {
				continue
			}
			var saved marker
			if json.Unmarshal(data, &saved) != nil || !saved.Acknowledged || !saved.CleanupPending {
				continue
			}
			m.cleanup(ctx, path, &saved)
			attempted++
			if attempted >= 10 {
				return
			}
		}
		if err == io.EOF {
			return
		}
	}
}
func (m *Monitor) cleanup(ctx context.Context, path string, saved *marker) {
	if !saved.Acknowledged || !saved.CleanupPending || !saved.Report.RuntimeStopped || !safeID.MatchString(saved.ID) {
		return
	}
	cleaner, ok := m.Runtime.(interface {
		Cleanup(context.Context, Command) error
	})
	if !ok {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	if cleaner.Cleanup(ctx, Command{ID: saved.ID, HostID: saved.HostID, ClusterID: saved.ClusterID}) == nil {
		saved.CleanupPending = false
		_ = atomicJSON(path, saved)
	}
}
