package replication

import (
	"context"
	"github.com/DATA-DOG/go-sqlmock"
	"testing"
)

func TestGTIDProgressUsesOneSourceSnapshotAndIncludesSeedHistory(t *testing.T) {
	db, mock, err := sqlmock.New()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	result := Observation{SourceUUID: "source", ExecutedGTID: "source:1-80", ReceivedGTID: "source:81-90"}
	mock.ExpectQuery("SELECT @@server_uuid").WillReturnRows(sqlmock.NewRows([]string{"uuid", "ro", "sro", "gtid"}).AddRow("source", false, false, "source:1-100"))
	mock.ExpectQuery("SELECT GTID_SUBTRACT").WithArgs("source:1-100", "source:1-80", "source:1-80", "source:1-100", "source:1-100", "source:1-80,source:81-90", "source:81-90", "source:1-80").WillReturnRows(sqlmock.NewRows([]string{"missing", "errant", "unreceived", "pending"}).AddRow("source:81-100", "", "source:91-100", "source:81-90"))
	if err := probeGTIDProgress(context.Background(), db, &result); err != nil {
		t.Fatal(err)
	}
	if !result.GTIDComparisonValid || result.PrimaryExecutedGTID != "source:1-100" || result.UnreceivedGTID != "source:91-100" || result.PendingGTID != "source:81-90" {
		t.Fatalf("잘못된 GTID 관측: %+v", result)
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}

func TestGTIDProgressRejectsForeignSource(t *testing.T) {
	db, mock, err := sqlmock.New()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	mock.ExpectQuery("SELECT @@server_uuid").WillReturnRows(sqlmock.NewRows([]string{"uuid", "ro", "sro", "gtid"}).AddRow("foreign", false, false, "foreign:1-100"))
	result := Observation{SourceUUID: "source"}
	if err := probeGTIDProgress(context.Background(), db, &result); err == nil || result.GTIDComparisonValid {
		t.Fatal("다른 Source를 동기화 근거로 사용함")
	}
	if err := mock.ExpectationsWereMet(); err != nil {
		t.Fatal(err)
	}
}
