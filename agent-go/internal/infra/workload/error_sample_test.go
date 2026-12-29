package workload

import (
	"context"
	"encoding/json"
	"github.com/DATA-DOG/go-sqlmock"
	mysql "github.com/go-sql-driver/mysql"

	"testing"
)

func TestErrorSamplePreservesRawDriverMessage(t *testing.T) {
	sample := errorSample(&mysql.MySQLError{Number: 1062, SQLState: [5]byte{'2', '3', '0', '0', '0'}, Message: "Duplicate entry 'private-customer-value' for key 'lesson_orders.PRIMARY'"}, "INSERT", 1)
	if sample.Code != "MYSQL_1062" || sample.SQLState != "23000" || sample.RequestNumber != 1 {
		t.Fatalf("unexpected evidence: %+v", sample)
	}
	data, _ := json.Marshal(sample)
	var saved map[string]any
	json.Unmarshal(data, &saved)
	if saved["message"] != "Error 1062 (23000): Duplicate entry 'private-customer-value' for key 'lesson_orders.PRIMARY'" {
		t.Fatalf("driver message not preserved: %s", data)
	}
}

func TestDuplicateInsertCapturesRequestAndRollsBack(t *testing.T) {
	schema, spec := fixture()
	generator, _ := NewGenerator(schema, spec, "run")
	db, mock, err := sqlmock.New()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	mock.ExpectBegin()
	mock.ExpectPrepare("INSERT INTO").ExpectExec().WillReturnError(&mysql.MySQLError{Number: 1062, Message: "Duplicate entry 'private' for key 'rows.PRIMARY'"})
	mock.ExpectRollback()
	state, sample := transaction(context.Background(), db, generator, 8)
	if state != "failed" || sample.Phase != "INSERT" || sample.RequestNumber != 9 {
		t.Fatalf("invalid failure evidence: %s %+v", state, sample)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
