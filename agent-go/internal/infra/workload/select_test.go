package workload

import (
	"context"
	"github.com/DATA-DOG/go-sqlmock"
	"testing"
)

func TestSelectValidation(t *testing.T) {
	for _, query := range []string{"SELECT * FROM orders", "WITH x AS (SELECT 1) SELECT * FROM x;", "SELECT 'UPDATE; DELETE', `update` FROM t", "-- example\nSELECT COUNT(*) FROM t"} {
		if err := ValidateSelect(query); err != nil {
			t.Fatalf("%s: %v", query, err)
		}
	}
	for _, query := range []string{"DELETE FROM t", "SELECT 1; DELETE FROM t", "WITH x AS (SELECT 1) UPDATE t SET a=1", "SELECT * FROM t FOR UPDATE", "SELECT 1 INTO OUTFILE '/tmp/x'", "SELECT GET_LOCK('x',1)", "SELECT 1 /*! INTO OUTFILE 'x' */", "SELECT @a:=1", "SELECT 'unclosed"} {
		if ValidateSelect(query) == nil {
			t.Fatalf("accepted %s", query)
		}
	}
}
func TestSelectStreamsRowsAndCountsPayload(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectBegin()
	mock.ExpectExec("SET SESSION max_execution_time").WillReturnResult(sqlmock.NewResult(0, 0))
	mock.ExpectQuery("SELECT @@server_uuid").WillReturnRows(sqlmock.NewRows([]string{"uuid"}).AddRow("replica"))
	mock.ExpectQuery("SELECT value FROM t").WillReturnRows(sqlmock.NewRows([]string{"value"}).AddRow("abc").AddRow(nil).AddRow("defg")).RowsWillBeClosed()
	mock.ExpectRollback()
	outcome := selectRequest(context.Background(), db, Spec{Query: "SELECT value FROM t", QueryTimeoutSeconds: 10}, "replica", 0)
	if outcome.state != "read" || outcome.readRows != 3 || outcome.readBytes != 7 {
		t.Fatalf("%+v", outcome)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
func TestSelectDoesNotExecuteOnWrongReplica(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectBegin()
	mock.ExpectExec("SET SESSION max_execution_time").WillReturnResult(sqlmock.NewResult(0, 0))
	mock.ExpectQuery("SELECT @@server_uuid").WillReturnRows(sqlmock.NewRows([]string{"uuid"}).AddRow("wrong"))
	mock.ExpectRollback()
	outcome := selectRequest(context.Background(), db, Spec{Query: "SELECT 1", QueryTimeoutSeconds: 10}, "expected", 0)
	if outcome.state != "failed" || outcome.failure.Phase != "IDENTITY" {
		t.Fatalf("%+v", outcome)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}

func TestSelectFetchFailurePreservesPartialTransfer(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectBegin()
	mock.ExpectExec("SET SESSION max_execution_time").WillReturnResult(sqlmock.NewResult(0, 0))
	mock.ExpectQuery("SELECT @@server_uuid").WillReturnRows(sqlmock.NewRows([]string{"uuid"}).AddRow("replica"))
	mock.ExpectQuery("SELECT value FROM t").WillReturnRows(sqlmock.NewRows([]string{"value"}).AddRow("abc").AddRow("def").RowError(1, context.DeadlineExceeded)).RowsWillBeClosed()
	mock.ExpectRollback()
	result := selectRequest(context.Background(), db, Spec{Query: "SELECT value FROM t", QueryTimeoutSeconds: 1}, "", 0)
	if result.state != "failed" || result.readRows != 1 || result.readBytes != 3 || result.failure.Phase != "FETCH" {
		t.Fatalf("%+v", result)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
