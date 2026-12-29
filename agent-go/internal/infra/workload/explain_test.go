package workload

import (
	"context"
	"fmt"
	"github.com/DATA-DOG/go-sqlmock"
	"testing"
)

func TestSelectPreviewExplainsWithoutRunningWorkload(t *testing.T) {
	for _, failed := range []bool{false, true} {
		t.Run(fmt.Sprint(failed), func(t *testing.T) {
			db, mock, _ := sqlmock.New()
			defer db.Close()
			query := "SELECT amount FROM orders WHERE id >= 10"
			mock.ExpectBegin()
			mock.ExpectPrepare(query).WillBeClosed()
			expectation := mock.ExpectQuery("EXPLAIN FORMAT=TRADITIONAL " + query)
			if failed {
				expectation.WillReturnError(fmt.Errorf("EXPLAIN unavailable"))
			} else {
				expectation.WillReturnRows(sqlmock.NewRows([]string{"table", "type", "key", "rows", "Extra"}).AddRow("orders", "range", "PRIMARY", "1000", nil)).RowsWillBeClosed()
			}
			mock.ExpectRollback()
			report := runSelect(context.Background(), db, Command{Kind: "PREVIEW", Spec: Spec{Operation: "SELECT", Query: query, QueryTimeoutSeconds: 5, Options: Options{Concurrency: 1, TPS: 1, DurationSeconds: 1, RowsPerTransaction: 1}}}, "")
			if report.State != "SUCCEEDED" {
				t.Fatal(report)
			}
			result := report.Result.(map[string]any)
			if failed {
				if result["explainError"] != "EXPLAIN unavailable" {
					t.Fatal(result)
				}
			} else {
				plan := result["explain"].([]map[string]*string)
				if *plan[0]["rows"] != "1000" || plan[0]["Extra"] != nil {
					t.Fatal(plan)
				}
			}
			if err := mock.ExpectationsWereMet(); err != nil {
				t.Fatal(err)
			}
		})
	}
}
func TestReadSchemaLoadsVisibleOrderedIndexesWithoutTriggerPermission(t *testing.T) {
	db, mock, _ := sqlmock.New()
	defer db.Close()
	mock.ExpectQuery("SELECT COLUMN_NAME,DATA_TYPE,COLUMN_TYPE").WithArgs("db", "orders").WillReturnRows(sqlmock.NewRows([]string{"name", "type", "column_type"}).AddRow("id", "bigint", "bigint")).RowsWillBeClosed()
	mock.ExpectQuery("SELECT INDEX_NAME,NON_UNIQUE,COLUMN_NAME").WithArgs("db", "orders").WillReturnRows(sqlmock.NewRows([]string{"name", "non_unique", "column"}).AddRow("PRIMARY", 0, "id").AddRow("expression_idx", 1, nil).AddRow("expression_idx", 1, "id")).RowsWillBeClosed()
	schema, err := readQuerySchema(context.Background(), db, "db", "orders")
	if err != nil || len(schema.Indexes) != 2 || schema.Indexes[0].Columns[0] != "id" || schema.Indexes[1].Columns[0] != "" {
		t.Fatal(schema, err)
	}
	if err = mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
