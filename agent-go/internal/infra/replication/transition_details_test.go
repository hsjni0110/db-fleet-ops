package replication

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestStageDetailsSurviveJournalReload(t *testing.T) {
	handler := &TransitionHandler{Directory: t.TempDir()}
	result := &TransitionResult{TransitionID: "detail-test", Stages: map[string]time.Time{}}
	detail := "serverUuid=target read_only=false super_read_only=false"
	if err := handler.record(result, "TARGET_PROMOTED", detail); err != nil {
		t.Fatal(err)
	}
	if err := handler.record(result, "SERVICE_COMMITTED", "requestId=detail-test probeRowCount=1 commit=verified"); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(filepath.Join(handler.Directory, "transitions", "detail-test.json"))
	if err != nil {
		t.Fatal(err)
	}
	var saved TransitionResult
	if err = json.Unmarshal(raw, &saved); err != nil {
		t.Fatal(err)
	}
	if saved.StageDetails["TARGET_PROMOTED"] != detail || saved.Stages["TARGET_PROMOTED"].IsZero() {
		t.Fatalf("stage evidence lost: %+v", saved)
	}
}
