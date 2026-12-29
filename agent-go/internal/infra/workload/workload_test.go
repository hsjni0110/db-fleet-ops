package workload

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"github.com/DATA-DOG/go-sqlmock"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func ptr(n int64) *int64 { return &n }
func fixture() (Schema, Spec) {
	s := Schema{DatabaseName: "db`x", TableName: "rows", Engine: "InnoDB", Fingerprint: "fp", Columns: []Column{{Name: "id", DataType: "bigint", ColumnType: "bigint unsigned"}, {Name: "amount", DataType: "decimal", ColumnType: "decimal(20,2)", Precision: ptr(20), Scale: ptr(2)}, {Name: "text", DataType: "varchar", MaxLength: ptr(100)}}}
	p := Spec{DatabaseName: s.DatabaseName, TableName: s.TableName, Fingerprint: "fp", Rules: []Rule{{Column: "id", Kind: "SEQUENCE", Start: "18446744073709550000", Step: "1"}, {Column: "amount", Kind: "DECIMAL", Min: "9007199254740993.01", Max: "9007199254740993.99"}, {Column: "text", Kind: "TEMPLATE", Template: "{runId}-{sequence}"}}, Options: Options{Concurrency: 1, TPS: 10, DurationSeconds: 1, RowsPerTransaction: 1, Seed: 42}}
	return s, p
}
func TestGeneratorPrecisionSeedAndMetadata(t *testing.T) {
	s, p := fixture()
	g, err := NewGenerator(s, p, "run")
	if err != nil {
		t.Fatal(err)
	}
	a, row, err := g.Row(2)
	if err != nil {
		t.Fatal(err)
	}
	b, _, _ := g.Row(2)
	if !reflect.DeepEqual(a, b) || row["id"] != "18446744073709550002" {
		t.Fatal(row)
	}
	if !strings.Contains(g.SQL, "`db``x`") || strings.Contains(g.SQL, "9007199") {
		t.Fatal(g.SQL)
	}
	p.Fingerprint = "changed"
	if _, err = NewGenerator(s, p, "run"); err == nil {
		t.Fatal("drift accepted")
	}
}
func TestGeneratorRejectsBoundsLengthAndUnsupported(t *testing.T) {
	for _, change := range []func(*Schema, *Spec){func(s *Schema, p *Spec) { p.Rules[0].Start = "18446744073709551615" }, func(s *Schema, p *Spec) { p.Rules[1].Min = "1.001" }, func(s *Schema, p *Spec) { s.Columns[2].MaxLength = ptr(1) }, func(s *Schema, p *Spec) { p.Rules[0].Column = "unknown" }, func(s *Schema, p *Spec) { s.BlockedReasons = []string{"trigger"} }} {
		s, p := fixture()
		change(&s, &p)
		if _, err := NewGenerator(s, p, "run"); err == nil {
			t.Fatal("invalid rule accepted")
		}
	}
}
func TestCompositeFKTuple(t *testing.T) {
	s, p := fixture()
	s.ForeignKeys = []ForeignKey{{Name: "fk", Columns: []string{"id", "text"}}}
	p.Rules = p.Rules[1:2]
	p.ForeignKeyRules = []FKRule{{Constraint: "fk", Tuples: [][]string{{"1", "one"}, {"2", "two"}}}}
	g, e := NewGenerator(s, p, "run")
	if e != nil {
		t.Fatal(e)
	}
	for i := int64(0); i < 50; i++ {
		_, r, e := g.Row(i)
		if e != nil {
			t.Fatal(e)
		}
		if r["id"] == "1" && r["text"] != "one" || r["id"] == "2" && r["text"] != "two" {
			t.Fatal(r)
		}
	}
}
func TestCommitFailureIsUnknownWithoutReplay(t *testing.T) {
	s, p := fixture()
	g, _ := NewGenerator(s, p, "run")
	db, mock, e := sqlmock.New()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	mock.ExpectBegin()
	mock.ExpectPrepare("INSERT INTO").ExpectExec().WillReturnResult(sqlmock.NewResult(1, 1))
	mock.ExpectCommit().WillReturnError(errors.New("lost response"))
	state, _ := transaction(context.Background(), db, g, 0)
	if state != "unknown" {
		t.Fatal(state)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
func TestCancelledSchedulerDoesNotStart(t *testing.T) {
	s, p := fixture()
	g, _ := NewGenerator(s, p, "run")
	db, _, _ := sqlmock.New()
	defer db.Close()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	r := Execute(ctx, db, g, func(Result) {})
	if r.Attempted != 0 || r.NotStarted != 10 || !r.Complete {
		t.Fatal(r)
	}
}

type fakeRuntime struct {
	starts  int
	exists  bool
	running bool
	err     error
	result  *Report
}

func (f *fakeRuntime) Start(context.Context, Command) error {
	f.starts++
	f.exists = true
	f.running = true
	return nil
}
func (f *fakeRuntime) Query(context.Context, Command) (bool, bool, *Report, error) {
	return f.exists, f.running, f.result, f.err
}
func (f *fakeRuntime) Stop(context.Context, Command) error { f.running = false; return f.err }

type fakeClient struct{ reports []Report }

func (f *fakeClient) WorkloadCommands(context.Context) ([]Command, error) { return nil, nil }
func (f *fakeClient) ReportWorkload(_ context.Context, _ string, r Report) error {
	f.reports = append(f.reports, r)
	return nil
}
func TestMonitorNeverReplaysObservedCommandAndPersistsSequence(t *testing.T) {
	dir := t.TempDir()
	runtime := &fakeRuntime{}
	client := &fakeClient{}
	m := &Monitor{Runtime: runtime, Client: client, Directory: dir}
	c := Command{ID: "one", State: "QUEUED", Deadline: time.Now().Add(time.Minute), LastSequence: 10}
	m.process(context.Background(), c)
	runtime.exists = false
	runtime.running = false
	m = &Monitor{Runtime: runtime, Client: client, Directory: dir}
	m.process(context.Background(), c)
	if runtime.starts != 1 {
		t.Fatal(runtime.starts)
	}
	last := client.reports[1]
	if last.Sequence != 12 || last.State != "REQUIRES_INSPECTION" || !last.RuntimeStopped {
		t.Fatal(last)
	}
	runtime.err = errors.New("daemon unavailable")
	m.process(context.Background(), c)
	if len(client.reports) != 2 {
		t.Fatal("acknowledged result was downgraded")
	}
	c.ID = "unconfirmed"
	c.State = "RUNNING"
	m.process(context.Background(), c)
	if client.reports[2].RuntimeStopped {
		t.Fatal("uncertain termination acknowledged")
	}
}
func TestDockerLimitsAndNoCredentialArguments(t *testing.T) {
	var calls [][]string
	dir := t.TempDir()
	d := Docker{HostID: "host", Image: "agent:image", Directory: dir, Send: func(_ context.Context, data []byte, args ...string) error {
		calls = append(calls, args)
		var got Command
		if json.Unmarshal(data, &got) != nil || got.Endpoint.Password != "secret-password" {
			t.Fatal("config stdin missing")
		}
		return nil
	}, Exec: func(_ context.Context, args ...string) ([]byte, error) {
		calls = append(calls, args)
		return []byte("ok"), nil
	}}
	c := Command{ID: "one", HostID: "host", ClusterID: "cluster", Deadline: time.Now().Add(time.Minute), CPU: .5, MemoryBytes: 256 << 20, StorageBytes: 64 << 20, Endpoint: Endpoint{Password: "secret-password"}}
	if err := d.Start(context.Background(), c); err != nil {
		t.Fatal(err)
	}
	all := fmtCalls(calls)
	for _, s := range []string{"--read-only", "--restart=no", "--memory=268435456", "--cpus=0.5", "size=67108864", "workload-runner"} {
		if !strings.Contains(all, s) {
			t.Fatal(s)
		}
	}
	if strings.Contains(all, "secret-password") || strings.Contains(all, "docker.sock") {
		t.Fatal(all)
	}
	entries, _ := os.ReadDir(dir)
	if len(entries) > 0 {
		t.Fatal("request left on disk")
	}
}
func fmtCalls(c [][]string) string { b, _ := json.Marshal(c); return string(b) }
func TestAtomicCheckpoint(t *testing.T) {
	path := filepath.Join(t.TempDir(), "result.json")
	if err := atomicJSON(path, Report{State: "RUNNING"}); err != nil {
		t.Fatal(err)
	}
	st, _ := os.Stat(path)
	if st.Mode().Perm() != 0600 {
		t.Fatal(st.Mode())
	}
}

var _ *sql.DB

func TestNullRatioCannotHideInvalidGenerator(t *testing.T) {
	s, p := fixture()
	s.Columns[0].Nullable = true
	p.Rules[0].NullPercent = 100
	p.Rules[0].Start = "not-a-number"
	if _, err := NewGenerator(s, p, "run"); err == nil {
		t.Fatal("null ratio hid invalid sequence")
	}
}
func TestSaturatedSchedulerHasBoundedQueue(t *testing.T) {
	s, p := fixture()
	p.Options.TPS = 1000
	g, err := NewGenerator(s, p, "run")
	if err != nil {
		t.Fatal(err)
	}
	db, mock, _ := sqlmock.New()
	defer db.Close()
	for i := 0; i < 20; i++ {
		mock.ExpectBegin().WillDelayFor(100 * time.Millisecond).WillReturnError(errors.New("fixture busy"))
	}
	r := Execute(context.Background(), db, g, func(Result) {})
	if r.Attempted > 12 || r.NotStarted < 988 || r.Attempted+r.NotStarted != 1000 {
		t.Fatalf("queue did not remain bounded: %+v", r)
	}
}

func TestOversizeResultFailsWithinReportLimit(t *testing.T) {
	path := filepath.Join(t.TempDir(), "result.json")
	if err := checkpointReport(path, Report{State: "SUCCEEDED", Result: map[string]any{"large": strings.Repeat("x", 512<<10)}}); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(path)
	var r Report
	json.Unmarshal(b, &r)
	if r.State != "FAILED" || len(b) > 512<<10 {
		t.Fatal("oversized report escaped")
	}
}
func TestDefaultExpressionIsNotGeneratedColumn(t *testing.T) {
	if generated(Column{Extra: "DEFAULT_GENERATED"}) {
		t.Fatal("default expression incorrectly excluded")
	}
	if !generated(Column{Extra: "VIRTUAL GENERATED"}) {
		t.Fatal("generated column included")
	}
}
func TestConfigRejectsNonTmpfsPath(t *testing.T) {
	if WriteConfig("/tmp/request.json", strings.NewReader("{}")) == nil {
		t.Fatal("unexpected config path")
	}
}
