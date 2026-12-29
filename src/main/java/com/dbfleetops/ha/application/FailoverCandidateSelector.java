package com.dbfleetops.ha.application;

import com.dbfleetops.ha.domain.GtidSet;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

/** 후보 선정과 진단 기록을 함께 반환해 화면의 설명이 실제 판단과 분리되지 않도록 합니다. */
public final class FailoverCandidateSelector {
    public record Decision(String phase, String status, String instanceId, String reason) {}

    public record Selection(
            ReplicaDeployment selected, String rejection, List<Decision> decisions) {}

    private final ObjectMapper json;

    public FailoverCandidateSelector(ObjectMapper json) {
        this.json = json;
    }

    /** BEST_EFFORT는 모든 현재 후보의 수신·적용 합집합을 포함하는 후보만 선택합니다. */
    public Selection bestEffort(List<ReplicaDeployment> candidates, String sourceUuid, Instant at) {
        var decisions = new ArrayList<Decision>();
        var sets = new LinkedHashMap<ReplicaDeployment, GtidSet>();
        for (var candidate : candidates) {
            try {
                var observation =
                        json.readTree(
                                Objects.requireNonNullElse(candidate.getObservationJson(), "{}"));
                String rejection = reject(candidate, observation, sourceUuid, at);
                if (rejection != null) {
                    decisions.add(decision("CANDIDATE_CHECK", "REJECTED", candidate, rejection));
                    continue;
                }
                String executed = observation.path("executedGtid").asText();
                String received = observation.path("receivedGtid").asText();
                sets.put(
                        candidate,
                        GtidSet.parse(executed + (received.isBlank() ? "" : "," + received)));
                decisions.add(
                        decision(
                                "CANDIDATE_CHECK",
                                "PASSED",
                                candidate,
                                "state="
                                        + candidate.getState()
                                        + " observedAt="
                                        + candidate.getObservedAt()
                                        + " sourceUuid="
                                        + sourceUuid
                                        + " serverUuid="
                                        + candidate.getServerUuid()
                                        + " identity=PASS freshness=PASS gtidFormat=PASS\n"
                                        + "executedGtid="
                                        + executed
                                        + "\nreceivedGtid="
                                        + received));
            } catch (java.io.IOException | IllegalArgumentException invalid) {
                decisions.add(decision("CANDIDATE_CHECK", "REJECTED", candidate, "GTID 관측 형식 오류"));
            }
        }
        if (sets.size() != candidates.size() || sets.isEmpty()) {
            return blocked(decisions, "모든 현재 후보의 신선한 GTID·신원 관측이 필요합니다.");
        }
        ReplicaDeployment selected = null;
        for (var entry : sets.entrySet()) {
            boolean coversAll = true;
            for (var other : sets.entrySet()) {
                if (entry.getKey() == other.getKey()) continue;
                boolean contains = entry.getValue().contains(other.getValue());
                coversAll &= contains;
                decisions.add(
                        decision(
                                "CANDIDATE_GTID_COMPARE",
                                contains ? "PASSED" : "REJECTED",
                                entry.getKey(),
                                "contains(executed ∪ received, candidate="
                                        + other.getKey().getId()
                                        + ")="
                                        + contains));
            }
            if (coversAll && selected == null) selected = entry.getKey();
        }
        if (selected == null) return blocked(decisions, "후보 GTID가 분기되었거나 전체 후보를 확인할 수 없습니다.");
        decisions.add(
                decision(
                        "CANDIDATE_SELECTED",
                        "SELECTED",
                        selected,
                        "모든 후보의 executed ∪ received 포함; 동률은 instanceId 오름차순; Agent 재검증·Fencing 후"
                                + " 승격"));
        return new Selection(selected, null, List.copyOf(decisions));
    }

    private String reject(
            ReplicaDeployment candidate, JsonNode observation, String sourceUuid, Instant at) {
        if (!Set.of("READY", "CATCHING_UP").contains(candidate.getState()))
            return "state=" + candidate.getState() + "; READY/CATCHING_UP 필요";
        if (!candidate.isObservationFreshAt(at)
                || candidate.getObservedAt().isAfter(at.plusSeconds(2)))
            return "관측 만료 또는 미래 시각: observedAt=" + candidate.getObservedAt();
        if (observation == null
                || !Objects.equals(sourceUuid, observation.path("sourceUuid").asText()))
            return "Source UUID 불일치 또는 미기록";
        if (!Objects.equals(candidate.getServerUuid(), observation.path("serverUuid").asText()))
            return "Replica UUID 불일치 또는 미기록";
        if (!observation.path("executedGtid").isTextual()
                || observation.path("executedGtid").asText().isBlank()
                || !observation.path("receivedGtid").isTextual())
            return "executedGtid/receivedGtid 근거 누락";
        return null;
    }

    private Selection blocked(List<Decision> decisions, String reason) {
        decisions.add(new Decision("ELECTION_BLOCKED", "BLOCKED", null, reason));
        return new Selection(null, reason, List.copyOf(decisions));
    }

    private Decision decision(
            String phase, String status, ReplicaDeployment candidate, String reason) {
        return new Decision(phase, status, candidate.getId(), reason);
    }
}
