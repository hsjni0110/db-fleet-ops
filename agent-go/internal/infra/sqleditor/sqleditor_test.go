package sqleditor

import (
	"context"
	"database/sql/driver"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"encoding/json"
	"errors"
	"github.com/DATA-DOG/go-sqlmock"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestSingleSQL(t *testing.T) {
	for _, s := range []string{"SELECT ';' AS x; -- hi\n", "SELECT 'it''s;safe'", "/* hi */ SHOW GRANTS", "GRANT TRIGGER ON `orders`.`events` TO 'app'@'%'"} {
		if e := ValidateSQL(s); e != nil {
			t.Errorf("valid %q: %v", s, e)
		}
	}
	for _, s := range []string{"", ";", "SELECT 1; SELECT 2", "SELECT 1;;", "BEGIN", "START TRANSACTION", "COMMIT", "ROLLBACK", "USE orders", "SET autocommit=0", "LOCK TABLES t WRITE", "CALL p()", "SELECT 'oops", "SELECT 1 /*!; DROP TABLE x */", "SELECT 'a\\'; SELECT 2", strings.Repeat("x", 65537), "CREATE TRIGGER x BEFORE INSERT ON t FOR EACH ROW BEGIN SET @a=1; SET @b=2; END"} {
		if ValidateSQL(s) == nil {
			t.Errorf("accepted %q", s[:min(80, len(s))])
		}
	}
}
func profile() []string {
	return []string{"GRANT USAGE ON *.* TO `orders_app`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `orders`.* TO `orders_app`@`%`"}
}
func TestGrantPolicy(t *testing.T) {
	base := profile()
	if !agentmysql.ServiceGrantsCompatible(base, "orders", "orders_app") {
		t.Fatal("base")
	}
	valid := append(profile(), "GRANT TRIGGER ON `orders`.`events` TO `orders_app`@`%`")
	if !agentmysql.ServiceGrantsCompatible(valid, "orders", "orders_app") {
		t.Fatal("table trigger")
	}
	for _, g := range []string{"GRANT TRIGGER ON `orders`.* TO `orders_app`@`%`", "GRANT TRIGGER ON `other`.`events` TO `orders_app`@`%`", "GRANT CREATE ON `orders`.* TO `orders_app`@`%`", "GRANT TRIGGER ON `orders`.`events` TO `orders_app`@`%` WITH GRANT OPTION"} {
		if agentmysql.ServiceGrantsCompatible(append(profile(), g), "orders", "orders_app") {
			t.Fatalf("unsafe grant %s", g)
		}
	}
}
func TestRowsPreserveNullPrecisionAndLimits(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	big := "18446744073709551615"
	decimal := "12345678901234567890.1234567890"
	mock.ExpectQuery("SELECT").WillReturnRows(sqlmock.NewRows([]string{"null", "empty", "int", "decimal"}).AddRow(nil, "", big, decimal))
	rows, _ := db.Query("SELECT")
	r, e := ReadRows(rows)
	rows.Close()
	if e != nil || r.Rows[0][0] != nil || *r.Rows[0][1] != "" || *r.Rows[0][2] != big || *r.Rows[0][3] != decimal {
		t.Fatalf("precision/null: %+v %v", r, e)
	}
	values := sqlmock.NewRows([]string{"v"})
	for i := 0; i < 1002; i++ {
		values.AddRow(driver.Value("row"))
	}
	mock.ExpectQuery("SELECT").WillReturnRows(values)
	rows, _ = db.Query("SELECT")
	r, e = ReadRows(rows)
	rows.Close()
	if e != nil || len(r.Rows) != 1000 || !r.Truncated {
		t.Fatal("row limit")
	}
	mock.ExpectQuery("SELECT").WillReturnRows(sqlmock.NewRows([]string{"v"}).AddRow(strings.Repeat("a", 1<<20)))
	rows, _ = db.Query("SELECT")
	r, e = ReadRows(rows)
	rows.Close()
	if e != nil || len(r.Rows) != 0 || !r.Truncated {
		t.Fatal("byte limit")
	}
}

type fakeClient struct {
	command     Command
	reports     []Report
	fail        bool
	rejectStart bool
}

func (f *fakeClient) SQLEditorCommands(context.Context) ([]Command, error) {
	return []Command{f.command}, nil
}
func (f *fakeClient) ReportSQLEditor(_ context.Context, _ string, r Report) error {
	f.reports = append(f.reports, r)
	if f.rejectStart && r.State == "RUNNING" {
		return errors.New("rejected")
	}
	if f.fail && r.State != "RUNNING" {
		return errors.New("lost")
	}
	return nil
}

type fakeExecutor struct{ calls int }

func (f *fakeExecutor) Execute(context.Context, Command) Report {
	f.calls++
	r := failure("")
	r.State = "SUCCEEDED"
	s := "private result"
	r.Result.Rows = [][]*string{{&s}}
	return r
}
func TestMarkerNeverReexecutesAndNeverStoresSQLOrResult(t *testing.T) {
	dir := t.TempDir()
	c := &fakeClient{command: Command{ID: "11111111-1111-4111-8111-111111111111", SQL: "private sql", Deadline: time.Now().Add(time.Minute)}, fail: true}
	e := &fakeExecutor{}
	m := &Monitor{Client: c, Runtime: e, Directory: dir}
	m.Poll(context.Background())
	m.Poll(context.Background())
	if e.calls != 1 || c.reports[len(c.reports)-1].State != "SUCCEEDED" {
		t.Fatal("memory replay")
	}
	b, _ := os.ReadFile(filepath.Join(dir, c.command.ID+".json"))
	if strings.Contains(string(b), "private") {
		t.Fatal("plaintext marker")
	}
	m = &Monitor{Client: c, Runtime: e, Directory: dir}
	m.Poll(context.Background())
	last := c.reports[len(c.reports)-1]
	if e.calls != 1 || last.State != "REQUIRES_INSPECTION" || last.RuntimeStopped {
		t.Fatal("restart replay")
	}
	c.fail = false
	m.Poll(context.Background())
	m.Poll(context.Background())
	if e.calls != 1 {
		t.Fatal("ack replay")
	}
}
func TestOwnershipAndRuntimeIDRefusal(t *testing.T) {
	c := Command{ID: "11111111-1111-4111-8111-111111111111", ServerUUID: "22222222-2222-4222-8222-222222222222", RuntimeID: strings.Repeat("a", 64), HostID: "host", InstanceID: "instance", SQL: "SELECT 1"}
	d := Docker{HostID: "host", Call: func(_ context.Context, _ []byte, args ...string) ([]byte, error) {
		if args[0] != "inspect" {
			t.Fatal("executed wrong target")
		}
		return json.Marshal([]any{map[string]any{"Id": c.RuntimeID, "State": map[string]bool{"Running": true}, "Config": map[string]any{"Labels": map[string]string{"db-fleetops.host-id": "other"}}}})
	}}
	if d.Execute(context.Background(), c).Result.ErrorCode != "OWNERSHIP_MISMATCH" {
		t.Fatal("ownership")
	}
	c.RuntimeID = "container-name"
	if d.Execute(context.Background(), c).Result.ErrorCode != "INVALID_TARGET_OR_SQL" {
		t.Fatal("mutable runtime")
	}
}
func TestQueryTimeoutIsUnconfirmed(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectQuery("SELECT SLEEP").WillDelayFor(100 * time.Millisecond).WillReturnRows(sqlmock.NewRows([]string{"sleep"}).AddRow(0))
	conn, _ := db.Conn(context.Background())
	defer conn.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
	defer cancel()
	r := ExecuteOnConnection(ctx, conn, Command{SQL: "SELECT SLEEP(30)"})
	if r.State != "REQUIRES_INSPECTION" || r.RuntimeStopped {
		t.Fatalf("timeout %+v", r)
	}
}

func TestCTEStatementKind(t *testing.T) {
	for sql, want := range map[string]string{"WITH cte AS (SELECT 1) UPDATE t SET x=2": "UPDATE", "WITH c AS (SELECT 'DELETE') SELECT * FROM c": "SELECT"} {
		if got := statementKeyword(sql); got != want {
			t.Fatalf("%s: %s", sql, got)
		}
	}
}

func TestRunningRejectionDoesNotExecute(t *testing.T) {
	c := &fakeClient{command: Command{ID: "11111111-1111-4111-8111-111111111111", SQL: "SELECT 1", Deadline: time.Now().Add(time.Minute)}, rejectStart: true}
	e := &fakeExecutor{}
	m := &Monitor{Client: c, Runtime: e, Directory: t.TempDir()}
	m.Poll(context.Background())
	if e.calls != 0 {
		t.Fatal("거절된 실행 시작")
	}
	last := c.reports[len(c.reports)-1]
	if last.Result.ExecutionStarted || !last.RuntimeStopped {
		t.Fatal("시작 전 실패 표시")
	}
}
func TestEntireResultByteLimit(t *testing.T) {
	r := failure("").Result
	r.ServiceGrants = []string{strings.Repeat("a", 2<<20)}
	r.HACompatible = true
	boundResult(&r)
	b, _ := json.Marshal(r)
	if len(b) > 1<<20 || r.HACompatible {
		t.Fatal("전체 결과 제한")
	}
}

func TestMarkerCreationIsExclusive(t *testing.T) {
	path := filepath.Join(t.TempDir(), "marker.json")
	if err := createMarker(path, marker{ID: "first"}); err != nil {
		t.Fatal(err)
	}
	if err := createMarker(path, marker{ID: "second"}); !os.IsExist(err) {
		t.Fatalf("배타적 생성 실패: %v", err)
	}
	b, _ := os.ReadFile(path)
	if strings.Contains(string(b), "second") {
		t.Fatal("기존 실행 기록 덮어씀")
	}
}

func TestUnsignedLastInsertIDPreserved(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectExec("INSERT").WillReturnResult(sqlmock.NewResult(-1, 1))
	mock.ExpectQuery("SHOW GRANTS").WillReturnRows(sqlmock.NewRows([]string{"Grants"}))
	conn, _ := db.Conn(context.Background())
	defer conn.Close()
	r := ExecuteOnConnection(context.Background(), conn, Command{SQL: "INSERT INTO t VALUES ()", ServiceUsername: "orders_app"})
	if r.Result.LastInsertID == nil || *r.Result.LastInsertID != "18446744073709551615" || *r.Result.AffectedRows != "1" {
		t.Fatalf("unsigned ID 손실: %+v", r.Result)
	}
}

func TestResultStatementsUseSingleQuery(t *testing.T) {
	for _, query := range []string{"(SELECT 1)", "(/* 주석 */ SELECT 1)", "CHECK TABLE events", "ANALYZE TABLE events", "CHECKSUM TABLE events", "OPTIMIZE TABLE events", "REPAIR TABLE events", "HELP 'SELECT'"} {
		t.Run(query, func(t *testing.T) {
			db, mock, _ := sqlmock.New(sqlmock.QueryMatcherOption(sqlmock.QueryMatcherEqual))
			defer db.Close()
			mock.ExpectQuery(query).WillReturnRows(sqlmock.NewRows([]string{"value"}).AddRow("result"))
			mock.ExpectQuery("SHOW GRANTS FOR 'orders_app'@'%'").WillReturnRows(sqlmock.NewRows([]string{"Grants"}))
			conn, _ := db.Conn(context.Background())
			defer conn.Close()
			r := ExecuteOnConnection(context.Background(), conn, Command{SQL: query, ServiceUsername: "orders_app"})
			if r.State != "SUCCEEDED" || len(r.Result.Rows) != 1 || *r.Result.Rows[0][0] != "result" {
				t.Fatalf("결과 행 손실: %+v", r)
			}
			if err := mock.ExpectationsWereMet(); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestAccountStatementBinlogClassification(t *testing.T) {
	for _, query := range []string{"GRANT TRIGGER ON orders.events TO 'app'@'%'", "REVOKE TRIGGER ON orders.events FROM 'app'@'%'", "CREATE /* x */ USER 'u'@'%'", "alter\n-- note\nUSER 'u'@'%' IDENTIFIED BY 'secret'", "DROP USER 'u'@'%'", "RENAME USER 'u'@'%' TO 'v'@'%'", "CREATE ROLE 'r'", "DROP ROLE 'r'"} {
		if !localAccountStatement(query) {
			t.Fatalf("로컬 계정 SQL 누락: %s", query)
		}
	}
	for _, query := range []string{"CREATE TABLE users(id INT)", "ALTER TABLE users ADD x INT", "DROP TABLE users", "CREATE TRIGGER t BEFORE INSERT ON events FOR EACH ROW SET @x=1", "INSERT INTO users VALUES(1)", "UPDATE users SET id=2", "DELETE FROM users", "SELECT 'GRANT'", "CREATE DATABASE example"} {
		if localAccountStatement(query) {
			t.Fatalf("업무 SQL 복제 제외: %s", query)
		}
	}
}
func TestAccountSQLDisablesBinlogBeforeSingleExecution(t *testing.T) {
	db, mock, _ := sqlmock.New(sqlmock.QueryMatcherOption(sqlmock.QueryMatcherEqual))
	defer db.Close()
	query := "GRANT TRIGGER ON orders.events TO 'orders_app'@'%'"
	mock.ExpectExec("SET SESSION sql_log_bin=0").WillReturnResult(sqlmock.NewResult(0, 0))
	mock.ExpectExec(query).WillReturnResult(sqlmock.NewResult(0, 0))
	mock.ExpectQuery("SHOW GRANTS FOR 'orders_app'@'%'").WillReturnRows(sqlmock.NewRows([]string{"Grants"}))
	conn, _ := db.Conn(context.Background())
	defer conn.Close()
	r := ExecuteOnConnection(context.Background(), conn, Command{SQL: query, ServiceUsername: "orders_app"})
	if r.State != "SUCCEEDED" || !r.Result.ExecutionStarted {
		t.Fatalf("계정 SQL 실행: %+v", r)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
func TestAccountSQLSetupFailureDoesNotExecute(t *testing.T) {
	db, mock, _ := sqlmock.New(sqlmock.QueryMatcherOption(sqlmock.QueryMatcherEqual))
	defer db.Close()
	mock.ExpectExec("SET SESSION sql_log_bin=0").WillReturnError(errors.New("denied"))
	conn, _ := db.Conn(context.Background())
	defer conn.Close()
	r := ExecuteOnConnection(context.Background(), conn, Command{SQL: "CREATE USER 'u'@'%'"})
	if r.Result.ExecutionStarted || r.State != "FAILED" {
		t.Fatalf("설정 실패 뒤 실행: %+v", r)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
