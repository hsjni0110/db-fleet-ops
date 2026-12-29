package workload

import (
	"context"
	"database/sql"
	"os"
	"os/exec"
	"testing"
	"time"
)

// 명시적으로 지정한 격리 fixture에서만 실행하며 운영 DB를 자동 선택하지 않는다.
func TestIsolatedMySQLFixture(t *testing.T) {
	dsn := os.Getenv("WORKLOAD_FIXTURE_DSN")
	if dsn == "" {
		t.Skip("isolated fixture DSN not provided")
	}
	db, err := sql.Open("mysql", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	for _, q := range []string{"CREATE DATABASE workload_fixture", "CREATE TABLE workload_fixture.entries (id BIGINT NOT NULL PRIMARY KEY, amount DECIMAL(20,2) NOT NULL, label VARCHAR(100) NOT NULL) ENGINE=InnoDB"} {
		if _, err = db.ExecContext(ctx, q); err != nil {
			t.Fatal(err)
		}
	}
	schema, err := ReadSchema(ctx, db, "workload_fixture", "entries")
	if err != nil {
		t.Fatal(err)
	}
	spec := Spec{DatabaseName: schema.DatabaseName, TableName: schema.TableName, Fingerprint: schema.Fingerprint, Options: Options{Concurrency: 2, TPS: 20, DurationSeconds: 1, RowsPerTransaction: 2, Seed: 2}, Rules: []Rule{{Column: "id", Kind: "SEQUENCE", Start: "1", Step: "1"}, {Column: "amount", Kind: "DECIMAL", Min: "9007199254740993.01", Max: "9007199254740993.99"}, {Column: "label", Kind: "TEMPLATE", Template: "fixture-{sequence}"}}}
	g, err := NewGenerator(schema, spec, "fixture")
	if err != nil {
		t.Fatal(err)
	}
	for i := int64(0); i < 10; i++ {
		if _, _, err = g.Row(i); err != nil {
			t.Fatal(err)
		}
	}
	var count int64
	if err = db.QueryRowContext(ctx, "SELECT COUNT(*) FROM workload_fixture.entries").Scan(&count); err != nil || count != 0 {
		t.Fatal(count, err)
	}
	r := Execute(ctx, db, g, func(Result) {})
	if err = db.QueryRowContext(ctx, "SELECT COUNT(*) FROM workload_fixture.entries").Scan(&count); err != nil {
		t.Fatal(err)
	}
	if r.Committed == 0 || r.Failed != 0 || r.Unknown != 0 || r.InsertedRows != count || r.Attempted+r.NotStarted != 20 {
		t.Fatalf("result=%+v rows=%d", r, count)
	}
	if _, err = db.ExecContext(ctx, "ALTER TABLE workload_fixture.entries ADD COLUMN changed INT"); err != nil {
		t.Fatal(err)
	}
	changed, err := ReadSchema(ctx, db, "workload_fixture", "entries")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = NewGenerator(changed, spec, "fixture"); err == nil {
		t.Fatal("schema drift accepted")
	}
}

func TestIsolatedDockerRunnerLifecycle(t *testing.T) {
	image := os.Getenv("WORKLOAD_FIXTURE_IMAGE")
	host := os.Getenv("WORKLOAD_FIXTURE_HOST")
	if image == "" || host == "" {
		t.Skip("isolated runner image/host not provided")
	}
	dsn := os.Getenv("WORKLOAD_FIXTURE_DSN")
	db, err := sql.Open("mysql", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	if _, err = db.ExecContext(ctx, "CREATE TABLE IF NOT EXISTS workload_fixture.docker_entries (id BIGINT PRIMARY KEY, stamp TIMESTAMP NOT NULL) ENGINE=InnoDB"); err != nil {
		t.Fatal(err)
	}
	schema, err := ReadSchema(ctx, db, "workload_fixture", "docker_entries")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	d := &Docker{HostID: "fixture-host", Image: image, Network: "bridge", Directory: dir, Exec: func(ctx context.Context, args ...string) ([]byte, error) {
		b, e := exec.CommandContext(ctx, "docker", args...).CombinedOutput()
		if e != nil {
			t.Logf("docker fixture operation failed: %s: %s", args[0], string(b))
		}
		return b, e
	}}
	client := &fakeClient{}
	monitor := &Monitor{Runtime: d, Client: client, Directory: dir}
	c := Command{ID: "isolated-docker-fixture", State: "QUEUED", HostID: "fixture-host", ClusterID: "fixture-cluster", Kind: "RUN", CPU: .5, MemoryBytes: 256 << 20, StorageBytes: 64 << 20, Deadline: time.Now().Add(35 * time.Second), Endpoint: Endpoint{Host: host, Port: 3306, Username: "root"}, Spec: Spec{DatabaseName: "workload_fixture", TableName: "docker_entries", Fingerprint: schema.Fingerprint, Options: Options{Concurrency: 1, TPS: 10, DurationSeconds: 2, RowsPerTransaction: 1}, Rules: []Rule{{Column: "id", Kind: "SEQUENCE", Start: "100", Step: "1"}, {Column: "stamp", Kind: "CONSTANT", Value: "1970-01-01 00:00:01"}}}}
	defer d.call(context.Background(), "rm", "-f", name(c))
	for ctx.Err() == nil {
		monitor.process(ctx, c)
		r := client.reports[len(client.reports)-1]
		if r.RuntimeStopped {
			if r.State != "SUCCEEDED" {
				t.Fatalf("runner report: %+v", r)
			}
			stats := r.Result.(map[string]any)
			if stats["committed"].(float64) <= 0 || stats["failed"].(float64) != 0 {
				t.Fatalf("UTC timestamp insertion failed: %+v", r)
			}
			if exists, _, _, e := d.Query(ctx, c); e != nil || exists {
				t.Fatal("ACK did not remove owned stopped runner", e)
			}
			break
		}
		time.Sleep(200 * time.Millisecond)
	}
	if ctx.Err() != nil {
		t.Fatal(ctx.Err())
	}
	var count int64
	if err = db.QueryRowContext(ctx, "SELECT COUNT(*) FROM workload_fixture.docker_entries").Scan(&count); err != nil || count == 0 {
		t.Fatal(count, err)
	}
	monitor.process(ctx, c)
	var after int64
	db.QueryRowContext(ctx, "SELECT COUNT(*) FROM workload_fixture.docker_entries").Scan(&after)
	if after != count {
		t.Fatal("replayed workload")
	}
	t.Logf("runner committed %d rows, persisted final report and confirmed stop; repeated command did not replay", count)
	c.ID = "isolated-docker-stop-fixture"
	c.Spec.Options.DurationSeconds = 10
	c.Spec.Rules[0].Start = "1000"
	c.Deadline = time.Now().Add(25 * time.Second)
	defer d.call(context.Background(), "rm", "-f", name(c))
	monitor.process(ctx, c)
	time.Sleep(400 * time.Millisecond)
	c.StopRequested = true
	for ctx.Err() == nil {
		monitor.process(ctx, c)
		r := client.reports[len(client.reports)-1]
		if r.RuntimeStopped {
			if r.State != "STOPPED" {
				t.Fatalf("stop lost final report: %+v", r)
			}
			break
		}
		time.Sleep(200 * time.Millisecond)
	}
	if ctx.Err() != nil {
		t.Fatal(ctx.Err())
	}
	t.Log("SIGUSR1 stop retained final counters before confirmed Docker termination")

}
