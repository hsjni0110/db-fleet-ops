package main

import (
	"bytes"
	"db-fleetops-agent/internal/infra/sqleditor"
	"encoding/json"
	"strings"
	"testing"
)

func TestCommandEnvelopeAcceptsWorstCaseSQLExpansion(t *testing.T) {
	sql := "SELECT '" + strings.Repeat("<", 65527) + "'"
	if len(sql) != 65536 {
		t.Fatal("경계값 SQL 길이")
	}
	payload, err := json.Marshal(sqleditor.Command{SQL: sql})
	if err != nil {
		t.Fatal(err)
	}
	if len(payload) <= 128<<10 {
		t.Fatal("기존 입력 상한 초과 사례 필요")
	}
	c, err := decodeCommand(bytes.NewReader(payload))
	if err != nil || c.SQL != sql {
		t.Fatalf("유효한 SQL JSON 확장 거부: %v", err)
	}
}
func TestCommandEnvelopeStillRejectsOversizedSQLAndInput(t *testing.T) {
	payload, _ := json.Marshal(sqleditor.Command{SQL: "SELECT '" + strings.Repeat("<", 65528) + "'"})
	if _, err := decodeCommand(bytes.NewReader(payload)); err == nil {
		t.Fatal("64KiB 초과 SQL 허용")
	}
	if _, err := decodeCommand(strings.NewReader(strings.Repeat(" ", (512<<10)+1))); err == nil {
		t.Fatal("입력 상한 초과 허용")
	}
	payload, _ = json.Marshal(sqleditor.Command{SQL: "SELECT 1"})
	payload = append(payload, []byte(` {}`)...)
	if _, err := decodeCommand(bytes.NewReader(payload)); err == nil {
		t.Fatal("여분 JSON 허용")
	}
}
