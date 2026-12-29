package sqleditor

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"time"
)

type Client interface {
	SQLEditorCommands(context.Context) ([]Command, error)
	ReportSQLEditor(context.Context, string, Report) error
}
type Executor interface {
	Execute(context.Context, Command) Report
}
type Monitor struct {
	Client    Client
	Runtime   Executor
	Directory string
	mu        sync.Mutex
	results   map[string]Report
}
type marker struct {
	ID           string `json:"id"`
	Sequence     int64  `json:"sequence"`
	Acknowledged bool   `json:"acknowledged"`
}

func (m *Monitor) Run(ctx context.Context) {
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		m.Poll(ctx)
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// Poll은 SQL과 결과를 디스크에 저장하지 않고 실행 사실만 fsync한다. 재시작 후 실행 결과가 없으면 재실행을 금지한다.
func (m *Monitor) Poll(ctx context.Context) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if os.MkdirAll(m.Directory, 0700) != nil {
		return
	}
	if m.results == nil {
		m.results = map[string]Report{}
	}
	commands, err := m.Client.SQLEditorCommands(ctx)
	if err != nil {
		return
	}
	for _, c := range commands {
		if ctx.Err() != nil {
			return
		}
		if !uuidPattern.MatchString(c.ID) {
			continue
		}
		path := filepath.Join(m.Directory, c.ID+".json")
		saved := marker{ID: c.ID, Sequence: c.LastSequence}
		data, err := os.ReadFile(path)
		fresh := os.IsNotExist(err)
		if err != nil && !fresh {
			continue
		}
		if !fresh && json.Unmarshal(data, &saved) != nil {
			continue
		}
		if saved.Acknowledged {
			continue
		}
		if c.LastSequence > saved.Sequence {
			saved.Sequence = c.LastSequence
		}
		r, known := m.results[c.ID]
		if fresh {
			if createMarker(path, saved) != nil {
				continue
			}
			if time.Now().Before(c.Deadline) {
				saved.Sequence++
				if writeMarker(path, saved) != nil {
					continue
				}
				running := failure("")
				running.State = "RUNNING"
				running.RuntimeStopped = false
				running.Sequence = saved.Sequence
				reportCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
				startErr := m.Client.ReportSQLEditor(reportCtx, c.ID, running)
				cancel()
				if startErr == nil {
					r = m.Runtime.Execute(ctx, c)
				} else {
					r = failure("START_REPORT_UNCONFIRMED")
				}
			} else {
				r = failure("DEADLINE_EXPIRED")
			}
			m.results[c.ID] = r
		} else if !known {
			r = failure("RESULT_UNKNOWN_REPLAY_PROHIBITED")
			r.Result.ExecutionStarted = true
			r.State = "REQUIRES_INSPECTION"
			r.RuntimeStopped = false
		}
		saved.Sequence++
		r.Sequence = saved.Sequence
		if writeMarker(path, saved) != nil {
			continue
		}
		reportCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
		err = m.Client.ReportSQLEditor(reportCtx, c.ID, r)
		cancel()
		if err == nil {
			saved.Acknowledged = true
			if writeMarker(path, saved) == nil {
				delete(m.results, c.ID)
			}
		} else {
			m.results[c.ID] = r
		}
	}
}
func writeMarker(path string, v marker) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(filepath.Dir(path), ".marker-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if err = f.Chmod(0600); err == nil {
		_, err = f.Write(b)
	}
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(f.Name(), path)
	}
	if err != nil {
		return err
	}
	dir, err := os.Open(filepath.Dir(path))
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}

// 최초 marker 생성은 배타적이므로 두 Agent 프로세스가 겹쳐도 하나만 실행권을 얻는다.
func createMarker(path string, v marker) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	dir, err := os.Open(filepath.Dir(path))
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}
