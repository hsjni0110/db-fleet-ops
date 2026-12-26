package replication

import (
	"db-fleetops-agent/internal/port"
	"testing"
)

func TestTransitionStrategyRequiresExplicitLossConsent(t *testing.T) {
	for _, tc := range []struct {
		strategy, intent string
		accepted, valid  bool
	}{
		{"", "HA_FAILOVER", false, true}, {"LOSSLESS", "HA_FAILOVER", false, true}, {"BEST_EFFORT", "HA_FAILOVER", true, true},
		{"BEST_EFFORT", "HA_FAILOVER", false, false}, {"BEST_EFFORT", "PLANNED_SWITCHOVER", true, false}, {"BEST_EFFORT", "PITR_CUTOVER", true, false}, {"skip-fence", "HA_FAILOVER", true, false},
	} {
		actual, err := transitionStrategy(transitionRequest{Strategy: tc.strategy, Intent: tc.intent, DataLossAccepted: tc.accepted})
		if (err == nil) != tc.valid {
			t.Errorf("%+v: %v", tc, err)
		}
		if tc.strategy == "" && actual != "LOSSLESS" {
			t.Fatal("기본 전략 변경")
		}
	}
}

func TestBestEffortCompletionProofCannotBeReusedWithoutConsent(t *testing.T) {
	request := transitionRequest{Strategy: "BEST_EFFORT", Intent: "HA_FAILOVER", DataLossAccepted: true}
	proof := TransitionResult{Strategy: "BEST_EFFORT", DataLossPossible: true, WholeSeedVerified: true, CandidateSetVerified: true, RelayLogApplied: true}
	if !transitionDataProof(request, proof) {
		t.Fatal("유효한 가용성 우선 증거 거절")
	}
	for _, change := range []func(*transitionRequest, *TransitionResult){
		func(r *transitionRequest, p *TransitionResult) { r.Strategy = "" }, func(r *transitionRequest, p *TransitionResult) { r.DataLossAccepted = false },
		func(r *transitionRequest, p *TransitionResult) { r.Intent = "PLANNED_SWITCHOVER" }, func(r *transitionRequest, p *TransitionResult) { p.Strategy = "LOSSLESS" },
		func(r *transitionRequest, p *TransitionResult) { p.CandidateSetVerified = false }, func(r *transitionRequest, p *TransitionResult) { p.RelayLogApplied = false },
		func(r *transitionRequest, p *TransitionResult) { p.WholeSeedVerified = false }, func(r *transitionRequest, p *TransitionResult) { p.FinalGTID = "unknown" },
		func(r *transitionRequest, p *TransitionResult) { p.FinalGTIDIncluded = true }, func(r *transitionRequest, p *TransitionResult) { p.ErrantFree = true },
	} {
		r, p := request, proof
		change(&r, &p)
		if transitionDataProof(r, p) {
			t.Fatalf("불완전 또는 위조 증거 허용: %+v %+v", r, p)
		}
	}
}

func TestCandidateSetRequiresTargetAndUniqueOwnedIdentity(t *testing.T) {
	ref := port.InstanceRef{HostID: "host", InstanceID: "target", RuntimeID: "runtime", VolumeID: "volume", CommandID: "command"}
	candidate := transitionCandidate{Reference: ref, ServerUUID: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"}
	r := transitionRequest{Target: ref, TargetUUID: candidate.ServerUUID, Source: port.InstanceRef{InstanceID: "source"}, SourceUUID: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", Candidates: []transitionCandidate{candidate}}
	if err := validateCandidateSet(r); err != nil {
		t.Fatal(err)
	}
	for _, change := range []func(*transitionRequest){
		func(r *transitionRequest) { r.Candidates = nil }, func(r *transitionRequest) { r.Candidates = append(r.Candidates, r.Candidates[0]) },
		func(r *transitionRequest) { r.Candidates[0].Reference.RuntimeID = "stale" }, func(r *transitionRequest) { r.Candidates[0].Reference.CommandID = "" },
		func(r *transitionRequest) { r.Candidates[0].ServerUUID = r.SourceUUID }, func(r *transitionRequest) { r.Candidates[0].Reference.HostID = "foreign" },
	} {
		copy := r
		copy.Candidates = append([]transitionCandidate(nil), r.Candidates...)
		change(&copy)
		if validateCandidateSet(copy) == nil {
			t.Fatalf("부적격 후보 허용: %+v", copy)
		}
	}
}

func TestBestEffortGTIDShapeAllowsOnlyUntaggedIntervals(t *testing.T) {
	uuid := "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
	for _, tc := range []struct {
		set   string
		valid bool
	}{
		{"", true}, {uuid + ":1", true}, {uuid + ":1-9:12:20-30", true},
		{uuid + ":1-9, bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb:2-4", true},
		{uuid + ":Tag:1", false}, {uuid + ":1:Tag:2", false}, {uuid + ":0", false},
		{uuid + ":01", false}, {uuid + ":1-", false}, {uuid + ":1,", false},
	} {
		if untaggedGTIDSet(tc.set) != tc.valid {
			t.Errorf("GTID 형식 판정 오류: %q", tc.set)
		}
	}
}
