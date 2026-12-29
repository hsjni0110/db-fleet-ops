package workload

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/DATA-DOG/go-sqlmock"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestScheduleStartsZeroAndObservesDuration(t *testing.T) {
	for _, tps := range []int{1, 5} {
		t.Run(fmt.Sprint(tps), func(t *testing.T) {
			s, p := fixture()
			p.Options.TPS = tps
			g, e := NewGenerator(s, p, "run")
			if e != nil {
				t.Fatal(e)
			}
			db, mock, _ := sqlmock.New()
			defer db.Close()
			for n := 0; n < tps; n++ {
				mock.ExpectBegin()
				mock.ExpectPrepare("INSERT INTO").ExpectExec().WithArgs(fmt.Sprint(uint64(18446744073709550000)+uint64(n)), sqlmock.AnyArg(), fmt.Sprintf("run-%d", n)).WillReturnResult(sqlmock.NewResult(1, 1))
				mock.ExpectCommit()
			}
			r := Execute(context.Background(), db, g, func(Result) {})
			if r.Attempted != int64(tps) || r.Committed != int64(tps) || r.NotStarted != 0 || r.ElapsedSeconds < 1 || r.ActualTPS > float64(tps) {
				t.Fatalf("wrong schedule: %+v", r)
			}
			if e = mock.ExpectationsWereMet(); e != nil {
				t.Fatal(e)
			}
		})
	}
}
func TestDecimalRejectsRationalInAllBindings(t *testing.T) {
	for _, kind := range []string{"CONSTANT", "CHOICE", "FK", "DECIMAL"} {
		t.Run(kind, func(t *testing.T) {
			s, p := fixture()
			r := &p.Rules[1]
			r.Kind = kind
			r.Value = "1/2"
			r.Values = []string{"1/2"}
			r.Min = "1/2"
			r.Max = "1"
			if kind == "FK" {
				p.Rules = append(p.Rules[:1], p.Rules[2:]...)
				s.ForeignKeys = []ForeignKey{{Name: "fk", Columns: []string{"amount"}}}
				p.ForeignKeyRules = []FKRule{{Constraint: "fk", Tuples: [][]string{{"1/2"}}}}
			}
			if _, e := NewGenerator(s, p, "run"); e == nil {
				t.Fatal("rational syntax accepted")
			}
		})
	}
}
func TestTemporalDatabaseBounds(t *testing.T) {
	for _, v := range []struct {
		typ, value string
		ok         bool
	}{{"date", "0999-12-31", false}, {"date", "1000-01-01", true}, {"date", "9999-12-31", true}, {"datetime", "0999-12-31 23:59:59", false}, {"datetime", "1000-01-01 00:00:00", true}, {"datetime", "9999-12-31 23:59:59", true}, {"timestamp", "1970-01-01 00:00:00", false}, {"timestamp", "1970-01-01 00:00:01", true}, {"timestamp", "2038-01-19 03:14:07", true}, {"timestamp", "2038-01-19 03:14:08", false}} {
		t.Run(v.typ+v.value, func(t *testing.T) {
			if e := validateValue(Column{DataType: v.typ}, v.value); (e == nil) != v.ok {
				t.Fatalf("value=%s err=%v", v.value, e)
			}
		})
	}
}
func TestDateRuleValidatesBothEndpoints(t *testing.T) {
	for _, typ := range []string{"date", "datetime", "timestamp"} {
		s, p := fixture()
		s.Columns[2].DataType = typ
		p.Rules[2] = Rule{Column: "text", Kind: "DATE", Min: "1969-12-31T23:59:59Z", Max: "1971-01-01T00:00:00Z"}
		if typ != "timestamp" {
			p.Rules[2].Min = "0999-12-31T23:59:59Z"
			p.Rules[2].Max = "1001-01-01T00:00:00Z"
		}
		if _, e := NewGenerator(s, p, "run"); e == nil {
			t.Fatalf("invalid %s endpoint accepted", typ)
		}
	}
}
func TestDockerCleanupOwnedStoppedOnly(t *testing.T) {
	for _, mode := range []string{"owned", "foreign", "running", "missing"} {
		t.Run(mode, func(t *testing.T) {
			calls := []string{}
			d := &Docker{HostID: "host", Exec: func(_ context.Context, args ...string) ([]byte, error) {
				calls = append(calls, strings.Join(args, " "))
				switch args[0] {
				case "ps":
					if mode == "missing" {
						return nil, nil
					}
					return []byte("container-id"), nil
				case "inspect":
					host := "host"
					if mode == "foreign" {
						host = "foreign"
					}
					return []byte(fmt.Sprintf(`[{"Id":"container-id","Config":{"Labels":{"fleetops.host":%q,"fleetops.workload":"one","fleetops.cluster":"cluster"}},"State":{"Running":%t}}]`, host, mode == "running")), nil
				}
				return nil, nil
			}}
			cleaner, ok := any(d).(interface {
				Cleanup(context.Context, Command) error
			})
			if !ok {
				t.Fatal("cleanup missing")
			}
			e := cleaner.Cleanup(context.Background(), Command{ID: "one", HostID: "host", ClusterID: "cluster"})
			removed := false
			for _, c := range calls {
				if strings.HasPrefix(c, "rm ") {
					removed = true
					if c != "rm container-id" {
						t.Fatal("cleanup must target inspected immutable ID without force")
					}
				}
			}
			if removed != (mode == "owned") {
				t.Fatal(calls)
			}
			if (mode == "foreign" || mode == "running") && e == nil {
				t.Fatal("unsafe cleanup accepted")
			}
		})
	}
}

type cleanupRuntime struct {
	fakeRuntime
	cleanups   int
	cleanupErr error
}

func (f *cleanupRuntime) Cleanup(context.Context, Command) error {
	f.cleanups++
	if f.cleanupErr == nil {
		f.exists = false
	}
	return f.cleanupErr
}

type ackClient struct {
	fakeClient
	err error
}

func (f *ackClient) ReportWorkload(ctx context.Context, id string, r Report) error {
	f.fakeClient.ReportWorkload(ctx, id, r)
	return f.err
}
func TestCleanupOnlyAfterAckAndRetriesFromMarker(t *testing.T) {
	dir := t.TempDir()
	runtime := &cleanupRuntime{fakeRuntime: fakeRuntime{exists: true, result: &Report{State: "SUCCEEDED", Result: map[string]any{}}}, cleanupErr: errors.New("busy")}
	client := &ackClient{err: errors.New("offline")}
	m := &Monitor{Runtime: runtime, Client: client, Directory: dir}
	c := Command{ID: "one", HostID: "host", ClusterID: "cluster", State: "RUNNING"}
	m.process(context.Background(), c)
	if runtime.cleanups != 0 {
		t.Fatal("cleanup before ACK")
	}
	client.err = nil
	m.process(context.Background(), c)
	if runtime.cleanups != 1 {
		t.Fatal("missing ACK cleanup")
	}
	runtime.cleanupErr = nil
	m = &Monitor{Runtime: runtime, Client: client, Directory: dir}
	m.Poll(context.Background())
	if runtime.cleanups != 2 {
		t.Fatal("failed cleanup not retried after restart without commands")
	}
	m.process(context.Background(), c)
	if runtime.starts != 0 {
		t.Fatal("cleanup replayed DML")
	}
	b, e := os.ReadFile(filepath.Join(dir, "one.json"))
	if e != nil {
		t.Fatal("marker removed")
	}
	var stored map[string]any
	if json.Unmarshal(b, &stored) != nil {
		t.Fatal("invalid marker")
	}
}
