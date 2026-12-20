package replication

import (
	"context"
	"strings"
	"testing"
)

func TestSchemaFingerprintDetectsDDLButNotRowWrites(t *testing.T) {
	db, source, _ := sourceFixture(t)
	initial, err := schemaFingerprint(context.Background(), source.RuntimeID)
	if err != nil || len(initial) != 64 {
		t.Fatalf("스키마 근거 없음: %q %v", initial, err)
	}
	if _, err = db.Exec("INSERT INTO orders.pause_probe VALUES(606)"); err != nil {
		t.Fatal(err)
	}
	afterWrite, err := schemaFingerprint(context.Background(), source.RuntimeID)
	if err != nil || initial != afterWrite {
		t.Fatalf("업무 쓰기를 스키마 변경으로 판정: %v", err)
	}
	if err = rootSQL(context.Background(), source.RuntimeID, strings.NewReader("ALTER TABLE orders.pause_probe ADD COLUMN amount INT NOT NULL DEFAULT 0;")); err != nil {
		t.Fatal(err)
	}
	afterDDL, err := schemaFingerprint(context.Background(), source.RuntimeID)
	if err != nil || initial == afterDDL {
		t.Fatalf("미관리 DDL 변경 누락: %v", err)
	}
}
