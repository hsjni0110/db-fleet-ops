package workload

import (
	"context"
	"fmt"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

type blockingCleanupRuntime struct {
	attempts atomic.Int32
	observed chan bool
}

func (f *blockingCleanupRuntime) Start(context.Context, Command) error { return nil }
func (f *blockingCleanupRuntime) Stop(context.Context, Command) error  { return nil }
func (f *blockingCleanupRuntime) Query(context.Context, Command) (bool, bool, *Report, error) {
	f.observed <- f.attempts.Load() > 0
	return true, true, &Report{State: "RUNNING", Result: map[string]any{}}, nil
}
func (f *blockingCleanupRuntime) Cleanup(ctx context.Context, _ Command) error {
	f.attempts.Add(1)
	<-ctx.Done()
	return ctx.Err()
}

type activeCommandClient struct{ fakeClient }

func (f *activeCommandClient) WorkloadCommands(context.Context) ([]Command, error) {
	return []Command{{ID: "active", State: "RUNNING", Deadline: time.Now().Add(time.Minute)}}, nil
}
func pendingCleanupMarkers(t *testing.T, dir string) {
	t.Helper()
	for i := 0; i < 10; i++ {
		id := fmt.Sprintf("old-%d", i)
		if e := atomicJSON(filepath.Join(dir, id+".json"), marker{ID: id, Acknowledged: true, CleanupPending: true, Report: Report{State: "SUCCEEDED", RuntimeStopped: true}}); e != nil {
			t.Fatal(e)
		}
	}
}
func TestCleanupCannotDelayActiveObservation(t *testing.T) {
	dir := t.TempDir()
	pendingCleanupMarkers(t, dir)
	runtime := &blockingCleanupRuntime{observed: make(chan bool, 1)}
	m := Monitor{Runtime: runtime, Client: &activeCommandClient{}, Directory: dir}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	done := make(chan struct{})
	go func() { m.Poll(ctx); close(done) }()
	select {
	case cleanupFirst := <-runtime.observed:
		if cleanupFirst {
			t.Error("cleanup ran before active observation")
		}
	case <-time.After(300 * time.Millisecond):
		t.Error("blocking cleanup delayed active result collection")
	}
	cancel()
	<-done
}
func TestCleanupPassHasAggregateBudget(t *testing.T) {
	dir := t.TempDir()
	pendingCleanupMarkers(t, dir)
	runtime := &blockingCleanupRuntime{}
	m := Monitor{Runtime: runtime, Directory: dir}
	ctx, cancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	defer cancel()
	start := time.Now()
	m.retryCleanup(ctx)
	if elapsed := time.Since(start); elapsed > 1500*time.Millisecond {
		t.Fatalf("cleanup pass exceeded aggregate budget: %s", elapsed)
	}
	if runtime.attempts.Load() != 1 {
		t.Fatalf("continued cleanup after aggregate deadline: %d attempts", runtime.attempts.Load())
	}
}
