package replication

import (
	"context"
	"database/sql"
	"db-fleetops-agent/internal/port"
	"fmt"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

func transitionStrategy(r transitionRequest) (string, error) {
	strategy := r.Strategy
	if strategy == "" {
		strategy = "LOSSLESS"
	}
	if strategy != "LOSSLESS" && strategy != "BEST_EFFORT" {
		return "", fmt.Errorf("지원하지 않는 전환 전략")
	}
	if strategy == "BEST_EFFORT" && (r.Intent != "HA_FAILOVER" || !r.DataLossAccepted) {
		return "", fmt.Errorf("가용성 우선은 HA 장애 전환의 데이터 유실 명시 동의가 필요합니다")
	}
	return strategy, nil
}

// 후보 목록은 서버가 고정한 전체 Replica 집합이며 승격 후보도 반드시 포함한다.
func validateCandidateSet(r transitionRequest) error {
	instances, uuids := map[string]bool{}, map[string]bool{}
	found := false
	for _, c := range r.Candidates {
		ref := c.Reference
		uuid := strings.ToLower(c.ServerUUID)
		if ref.HostID != r.Target.HostID || ref.InstanceID == "" || ref.RuntimeID == "" || ref.VolumeID == "" || ref.CommandID == "" || ref.InstanceID == r.Source.InstanceID || !serverUUIDPattern.MatchString(uuid) || strings.EqualFold(uuid, r.SourceUUID) || instances[ref.InstanceID] || uuids[uuid] {
			return fmt.Errorf("전체 후보 소유권·신원 목록 미확인")
		}
		instances[ref.InstanceID], uuids[uuid] = true, true
		if ref.InstanceID == r.Target.InstanceID {
			if ref != r.Target || c.ServerUUID != r.TargetUUID {
				return fmt.Errorf("승격 후보 신원 불일치")
			}
			found = true
		}
	}
	if !found {
		return fmt.Errorf("전체 후보 목록에 승격 후보 없음")
	}
	return nil
}

func eligibleStoppedCandidate(o Observation, uuid, source string) bool {
	return stoppedCandidateIdentity(o, uuid, source) && o.ApplierRunning
}

func stoppedCandidateIdentity(o Observation, uuid, source string) bool {
	return o.ServerUUID == uuid && o.SourceUUID == source && o.ReadOnly && o.SuperReadOnly && o.AutoPosition && !o.Filtered && o.ApplierError == 0
}

// 원본의 마지막 GTID는 알 수 없다. seed 이후에는 원본 UUID의 추가분만 허용한다.
// 이 검증은 알려진 로컬/외부 UUID 오염을 막지만 완전한 errant-free 증명은 아니다.
func verifyKnownGTIDs(ctx context.Context, db *sql.DB, r transitionRequest, manifest SeedManifest, sets ...string) error {
	if strings.TrimSpace(manifest.ExecutedGTID) == "" || !untaggedGTIDSet(manifest.ExecutedGTID) {
		return fmt.Errorf("seed GTID에 지원하지 않는 tag 또는 구간 형식 발견")
	}
	for _, set := range sets {
		if !untaggedGTIDSet(set) {
			return fmt.Errorf("후보 GTID에 지원하지 않는 tag 또는 구간 형식 발견")
		}
		var extra string
		if err := db.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,?)", set, manifest.ExecutedGTID).Scan(&extra); err != nil {
			return fmt.Errorf("seed 이후 GTID 비교 실패")
		}
		// MySQL이 정규화한 차집합을 검사한다. 최대 GNO를 가정한 가상 구간은 만들지 않는다.
		for _, item := range strings.Split(extra, ",") {
			if strings.TrimSpace(item) == "" {
				continue
			}
			uuid := strings.TrimSpace(strings.SplitN(item, ":", 2)[0])
			if strings.EqualFold(uuid, r.SourceUUID) {
				continue
			}
			for _, c := range r.Candidates {
				if strings.EqualFold(uuid, c.ServerUUID) {
					return fmt.Errorf("후보 로컬 UUID 독립 트랜잭션 발견")
				}
			}
			return fmt.Errorf("seed 출처 밖의 GTID 분기 발견")
		}
	}
	return nil
}

func (h *TransitionHandler) inspectCandidateSet(ctx context.Context, r transitionRequest, manifest SeedManifest, target *sql.DB, requireCoverage bool) error {
	for _, c := range r.Candidates {
		actual, err := h.Runtime.Inspect(ctx, c.Reference)
		if err != nil || actual.State != "running" || actual.RuntimeID != c.Reference.RuntimeID {
			return fmt.Errorf("전체 후보 실행 소유권 미확인")
		}
		db, err := openDatabase("fleetops-db-"+c.Reference.InstanceID, r.Username, r.Password)
		if err != nil {
			return fmt.Errorf("후보 접속 실패")
		}
		var observation Observation
		err = probeTarget(ctx, db, &observation)
		db.Close()
		if err != nil || !eligibleStoppedCandidate(observation, c.ServerUUID, r.SourceUUID) {
			return fmt.Errorf("전체 후보 신원·읽기 전용·applier 상태 미확인")
		}
		if err = verifyKnownGTIDs(ctx, target, r, manifest, observation.ExecutedGTID, observation.ReceivedGTID); err != nil {
			return err
		}
		if requireCoverage {
			var missingExecuted, missingReceived string
			if err = target.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,@@GLOBAL.gtid_executed),GTID_SUBTRACT(?,@@GLOBAL.gtid_executed)", observation.ExecutedGTID, observation.ReceivedGTID).Scan(&missingExecuted, &missingReceived); err != nil || missingExecuted != "" || missingReceived != "" {
				return fmt.Errorf("후보 간 GTID 분기 또는 수신·실행 GTID 누락")
			}
		}
	}
	return nil
}

func (h *TransitionHandler) stoppedSourceFailover(ctx context.Context, task port.Task, r transitionRequest, manifest SeedManifest, result *TransitionResult) error {
	if err := validateCandidateSet(r); err != nil {
		return err
	}
	target, err := openDatabase("fleetops-db-"+r.Target.InstanceID, r.Username, r.Password)
	if err != nil {
		return fmt.Errorf("후보 관리 접속 실패")
	}
	defer target.Close()
	if err = h.inspectCandidateSet(ctx, r, manifest, target, false); err != nil {
		return err
	}
	// 종료된 원본을 시작하거나 조회하지 않고 후보의 관리 계정과 객체만 검사한다.
	accountRequest := r
	accountRequest.Source = r.Target
	if err = validateAccounts(ctx, accountRequest, false, manifest.Schemas...); err != nil {
		return err
	}
	if err = validateSourceObjects(ctx, r.Target.RuntimeID); err != nil {
		return err
	}
	if err = h.Authorize(ctx, task); err != nil {
		return fmt.Errorf("변경 직전 전환 권한 취소 또는 관측 만료")
	}
	return h.withWritePauseBudget(ctx, result, func(ctx context.Context) error {
		result.DataLossPossible = true
		if err := h.fenceStoppedSource(ctx, r.Source); err != nil {
			return err
		}
		result.Fenced = true
		if err := h.record(result, "SOURCE_FENCED", fmt.Sprintf("sourceUuid=%s runtimeId=%s fenced=%t", r.SourceUUID, r.Source.RuntimeID, result.Fenced)); err != nil {
			return err
		}
		// 수신 스레드를 고정하고 이미 받은 relay log만 SQL 스레드로 적용한다.
		if err := rootSQL(ctx, r.Target.RuntimeID, strings.NewReader("STOP REPLICA IO_THREAD;")); err != nil {
			return fmt.Errorf("후보 수신 relay log 고정 실패")
		}
		var before Observation
		if err := probeTarget(ctx, target, &before); err != nil || !eligibleStoppedCandidate(before, r.TargetUUID, r.SourceUUID) || before.ReceiverRunning {
			return fmt.Errorf("후보 relay log 적용 준비 미확인")
		}
		if err := h.record(result, "CATCHUP_STARTED", fmt.Sprintf("receivedGtid=%s\nexecutedGtid=%s", before.ReceivedGTID, before.ExecutedGTID)); err != nil {
			return err
		}
		if err := waitForReceivedGTIDs(ctx, target, before.ReceivedGTID); err != nil {
			return err
		}
		var seedMissing string
		if err := target.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,@@GLOBAL.gtid_executed)", manifest.ExecutedGTID).Scan(&seedMissing); err != nil || seedMissing != "" {
			return fmt.Errorf("전체 seed GTID 누락")
		}
		if err := h.inspectCandidateSet(ctx, r, manifest, target, true); err != nil {
			return err
		}
		// 완료 직전 SQL 스레드도 고정하고 대기 중인 작업이나 새 로컬 쓰기가 없음을 다시 확인한다.
		if err := rootSQL(ctx, r.Target.RuntimeID, strings.NewReader("STOP REPLICA SQL_THREAD;")); err != nil {
			return fmt.Errorf("후보 applier 고정 실패")
		}
		var frozen Observation
		if err := probeTarget(ctx, target, &frozen); err != nil || !stoppedCandidateIdentity(frozen, r.TargetUUID, r.SourceUUID) || frozen.ApplierRunning || frozen.ReceiverRunning {
			return fmt.Errorf("최종 후보 신원·applier 정지 상태 미확인")
		}
		if err := verifyKnownGTIDs(ctx, target, r, manifest, frozen.ExecutedGTID, frozen.ReceivedGTID); err != nil {
			return err
		}
		var receivedMissing string
		if err := target.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,?)", frozen.ReceivedGTID, frozen.ExecutedGTID).Scan(&receivedMissing); err != nil || receivedMissing != "" {
			return fmt.Errorf("applier 고정 후 수신 relay log 미적용")
		}
		schema, err := schemaFingerprint(ctx, r.Target.RuntimeID)
		if err != nil || schema != manifest.SchemaFingerprint {
			return fmt.Errorf("후보 서비스 스키마와 전체 seed 출처 불일치")
		}
		result.WholeSeedVerified, result.CandidateSetVerified, result.RelayLogApplied = true, true, true
		result.FinalGTID, result.FinalGTIDIncluded, result.ErrantFree = "", false, false
		if err = h.record(result, "BEST_EFFORT_DATA_VERIFIED", fmt.Sprintf("executedGtid=%s\nreceivedGtid=%s\nreceivedMissing=%s candidateSetVerified=%t wholeSeedVerified=%t", frozen.ExecutedGTID, frozen.ReceivedGTID, receivedMissing, result.CandidateSetVerified, result.WholeSeedVerified)); err != nil {
			return err
		}
		if err = detachReplication(ctx, r.Target.RuntimeID); err != nil {
			return err
		}
		return h.activate(ctx, r, result)
	})
}

func transitionDataProof(r transitionRequest, result TransitionResult) bool {
	strategy, err := transitionStrategy(r)
	if err != nil {
		return false
	}
	savedStrategy := result.Strategy
	if savedStrategy == "" {
		savedStrategy = "LOSSLESS"
	} // 기존 무손실 원장 호환
	if strategy != savedStrategy {
		return false
	}
	if result.DataLossPossible {
		return r.Strategy == "BEST_EFFORT" && r.DataLossAccepted && r.Intent == "HA_FAILOVER" && result.WholeSeedVerified && result.CandidateSetVerified && result.RelayLogApplied && result.FinalGTID == "" && !result.FinalGTIDIncluded && !result.ErrantFree
	}
	return result.WholeSeedVerified && result.FinalGTIDIncluded && result.ErrantFree
}

// 종료 전용 경로에서는 실행 중인 원본을 중지시키거나 다시 시작하지 않는다.
func (h *TransitionHandler) fenceStoppedSource(ctx context.Context, source port.InstanceRef) error {
	actual, err := h.Runtime.Inspect(ctx, source)
	if err != nil || actual.State != "exited" || actual.RuntimeID != source.RuntimeID || source.CommandID == "" || source.VolumeID == "" {
		return fmt.Errorf("종료 원본의 현재 소유권·실행 상태 미확인")
	}
	if err = exec.CommandContext(ctx, "docker", "update", "--restart=no", actual.RuntimeID).Run(); err != nil {
		return fmt.Errorf("기존 Primary 재시작 정책 해제 실패")
	}
	return h.inspectFence(ctx, source)
}

// 각 서버 대기는 드라이버의 5초 read timeout보다 짧게 한다. 전체 적용 예산은 10초다.
func waitForReceivedGTIDs(ctx context.Context, db *sql.DB, received string) error {
	attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	for {
		var waited int
		if err := db.QueryRowContext(attempt, "SELECT WAIT_FOR_EXECUTED_GTID_SET(?,1)", received).Scan(&waited); err != nil {
			return fmt.Errorf("수신 relay log 적용 실패 또는 시간 초과")
		}
		if waited == 0 {
			return nil
		}
		if waited != 1 || attempt.Err() != nil {
			return fmt.Errorf("수신 relay log 적용 시간 초과")
		}
	}
}

var untaggedGTIDIntervals = regexp.MustCompile(`^(:[1-9][0-9]*(-[1-9][0-9]*)?)+$`)

// 서버와 동일하게 tag 없는 GTID만 허용한다. 숫자 범위와 구간 유효성은 MySQL이 검증한다.
func untaggedGTIDSet(set string) bool {
	if strings.TrimSpace(set) == "" {
		return true
	}
	for _, item := range strings.Split(set, ",") {
		item = strings.TrimSpace(item)
		colon := strings.IndexByte(item, ':')
		if colon < 0 || !serverUUIDPattern.MatchString(item[:colon]) || !untaggedGTIDIntervals.MatchString(item[colon:]) {
			return false
		}
	}
	return true
}
