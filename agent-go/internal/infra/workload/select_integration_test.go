package workload

import (
	"context"
	"database/sql"
	mysql "github.com/go-sql-driver/mysql"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// 명시적으로 지정한 격리 DB에서 읽기 계정·대량 수신·취소·쓰기 차단을 검증한다.
func TestIsolatedSelectWorkload(t *testing.T) {
	dsn := os.Getenv("WORKLOAD_SELECT_FIXTURE_DSN")
	if dsn == "" {
		t.Skip("isolated SELECT fixture DSN not provided")
	}
	admin, err := sql.Open("mysql", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	for _, query := range []string{
		"CREATE DATABASE workload_select_fixture",
		"CREATE TABLE workload_select_fixture.entries(id INT PRIMARY KEY, payload VARCHAR(32), created_at DATETIME DEFAULT '2026-12-15 00:00:00')",
		"INSERT INTO workload_select_fixture.entries(id,payload) SELECT a.n+10*b.n+100*c.n+1000*d.n, REPEAT('x',32) FROM (SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a CROSS JOIN (SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b CROSS JOIN (SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c CROSS JOIN (SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) d",
		"CREATE USER 'select_fixture_reader'@'%' IDENTIFIED BY 'fixture-only-password'",
		"GRANT SELECT ON workload_select_fixture.* TO 'select_fixture_reader'@'%'",
	} {
		if _, err = admin.Exec(query); err != nil {
			t.Fatal(err)
		}
	}
	cfg, err := mysql.ParseDSN(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.User = "select_fixture_reader"
	cfg.Passwd = "fixture-only-password"
	cfg.DBName = "workload_select_fixture"
	reader, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	spec := Spec{Operation: "SELECT", DatabaseName: cfg.DBName, Query: "SELECT payload FROM entries", QueryTimeoutSeconds: 5, Options: Options{Concurrency: 2, TPS: 4, DurationSeconds: 1, RowsPerTransaction: 1}}
	ctx := context.Background()
	inspection, err := Inspect(ctx, reader, Spec{Operation: "SELECT", DatabaseName: cfg.DBName, TableName: "entries"})
	if err != nil || inspection["schema"] == nil {
		t.Fatal(inspection, err)
	}
	preview := runSelect(ctx, reader, Command{Kind: "PREVIEW", Spec: spec}, filepath.Join(t.TempDir(), "preview.json"))
	if preview.State != "SUCCEEDED" {
		t.Fatal(preview)
	}
	if plan, ok := preview.Result.(map[string]any)["explain"]; !ok || plan == nil {
		t.Fatal("EXPLAIN plan missing", preview)
	}
	if len(inspection["schema"].(Schema).Indexes) == 0 {
		t.Fatal("read account index metadata missing")
	}
	period := spec
	period.Query = "SELECT id, created_at FROM entries WHERE created_at >= '2026-12-01 00:00:00' AND created_at < '2027-01-01 00:00:00' ORDER BY created_at, id LIMIT 100000"
	periodPreview := runSelect(ctx, reader, Command{Kind: "PREVIEW", Spec: period}, filepath.Join(t.TempDir(), "period.json"))
	if periodPreview.State != "SUCCEEDED" || periodPreview.Result.(map[string]any)["explain"] == nil {
		t.Fatal("period EXPLAIN failed", periodPreview)
	}
	result := runSelect(ctx, reader, Command{Kind: "RUN", Spec: spec}, filepath.Join(t.TempDir(), "result.json"))
	metrics := result.Result.(Result)
	if metrics.CompletedQueries != 4 || metrics.ReadRows != 40000 || metrics.ReadBytes != 1280000 || metrics.Committed != 0 || metrics.InsertedRows != 0 || metrics.Failed != 0 {
		t.Fatalf("%+v", metrics)
	}
	spec.Query = "SELECT SLEEP(5)"
	spec.QueryTimeoutSeconds = 1
	started := time.Now()
	outcome := selectRequest(ctx, reader, spec, "", 0)
	if outcome.state != "failed" || time.Since(started) > 3*time.Second {
		t.Fatalf("timeout not enforced: %+v", outcome)
	}
	spec.Query = "UPDATE entries SET payload='changed'"
	outcome = selectRequest(ctx, reader, spec, "", 0)
	if outcome.state != "failed" {
		t.Fatal("read-only connection permitted UPDATE")
	}
	var changed int
	if err = admin.QueryRow("SELECT COUNT(*) FROM workload_select_fixture.entries WHERE payload <> REPEAT('x',32)").Scan(&changed); err != nil || changed != 0 {
		t.Fatal(changed, err)
	}
}
