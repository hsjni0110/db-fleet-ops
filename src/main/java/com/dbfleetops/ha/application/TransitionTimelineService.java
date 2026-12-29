package com.dbfleetops.ha.application;

import com.dbfleetops.ha.domain.TransitionRun;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 저장된 Controller 사건과 Agent 단계 시각만 읽으며 누락된 실행 순서나 소요 시간을 추정하지 않습니다. */
@Service
@Transactional(readOnly = true)
public class TransitionTimelineService {
    private static final List<String> AGENT_STAGES =
            List.of(
                    "WRITE_DRAIN_STARTED",
                    "WRITE_DRAIN_ABORTED",
                    "WRITE_PAUSE_STARTED",
                    "WRITE_PAUSE_BUDGET_EXCEEDED",
                    "FINAL_GTID_VERIFIED",
                    "BEST_EFFORT_DATA_VERIFIED",
                    "CATCHUP_STARTED",
                    "SOURCE_FENCED",
                    "PITR_APPROVAL_VERIFIED",
                    "TARGET_PROMOTED",
                    "ROUTING_APPLIED",
                    "ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS",
                    "SERVICE_COMMITTED",
                    "RECONCILED");
    private static final List<String> BOOLEAN_EVIDENCE =
            List.of(
                    "dataLossPossible",
                    "fenced",
                    "wholeSeedVerified",
                    "finalGtidIncluded",
                    "errantFree",
                    "candidateSetVerified",
                    "relayLogApplied",
                    "pitrVerified",
                    "verified",
                    "mutationStarted",
                    "serviceRestored");
    private static final List<String> TEXT_EVIDENCE =
            List.of(
                    "strategy",
                    "finalGtid",
                    "sourceRuntimeId",
                    "targetRuntimeId",
                    "sourceUuid",
                    "targetUuid");
    private final EntityManager em;
    private final ObjectMapper json;

    public TransitionTimelineService(EntityManager em, ObjectMapper json) {
        this.em = em;
        this.json = json;
    }

    /**
     * sequence는 출처별 표시 번호입니다. Controller는 저장 순서, Agent는 고정 허용 목록 순서이며 서로 다른 시계 사이의 인과 순서를 뜻하지 않습니다.
     * Agent recordedAt은 해당 단계의 최초 발견 시각이 아니라 현재 저장된 근거 스냅샷의 수신 시각이며, 이전 이력에서 알 수 없으면 null입니다.
     */
    public record Event(
            String id,
            int sequence,
            String phase,
            String status,
            String targetInstanceId,
            Instant occurredAt,
            Instant recordedAt,
            String reason,
            String evidenceSource) {}

    /** LEGACY는 요청부터 기록된 사건 이력이 없어 기존 저장 시각으로 누락된 이정표를 보완함을 뜻합니다. */
    public record Timeline(
            String transitionId,
            String sourceInstanceId,
            String targetInstanceId,
            List<Event> events,
            String coverage,
            Map<String, Object> evidence,
            Instant evidenceRecordedAt) {}

    /** 요청 클러스터에 속하는 전환의 읽기 전용 타임라인을 반환합니다. */
    public Timeline get(String clusterId, String transitionId) {
        var run = em.find(TransitionRun.class, transitionId);
        if (run == null || !clusterId.equals(run.getClusterId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "전환 이력을 찾을 수 없습니다.");
        }
        var events = new ArrayList<Event>();
        for (var event : run.getTimelineEvents()) {
            events.add(
                    new Event(
                            event.getId(),
                            0,
                            event.getPhase(),
                            event.getStatus(),
                            event.getTargetInstanceId(),
                            event.getOccurredAt(),
                            event.getRecordedAt(),
                            event.getReason(),
                            "CONTROLLER"));
        }
        boolean legacy = events.stream().noneMatch(event -> event.phase().equals("REQUESTED"));
        if (legacy) {
            var recordedEvents = new ArrayList<>(events);
            events.clear();
            milestone(events, run, "REQUESTED", "REQUESTED", run.getCreatedAt());
            milestone(
                    events,
                    run,
                    "SERVICE_RESTORED",
                    "SERVICE_RESTORED",
                    run.getServiceRestoredAt());
            milestone(
                    events, run, "PROTECTION_RESTORED", "PROTECTED", run.getProtectionRestoredAt());
            events.addAll(recordedEvents);
        }
        addAgentStages(events, run);
        var ordered = new ArrayList<Event>();
        for (var event : events) {
            ordered.add(
                    new Event(
                            event.id(),
                            ordered.size() + 1,
                            event.phase(),
                            event.status(),
                            event.targetInstanceId(),
                            event.occurredAt(),
                            event.recordedAt(),
                            event.reason(),
                            event.evidenceSource()));
        }
        return new Timeline(
                run.getId(),
                run.getSourceInstanceId(),
                run.getTargetInstanceId(),
                List.copyOf(ordered),
                legacy ? "LEGACY" : "RECORDED",
                resultEvidence(run),
                run.getEvidenceRecordedAt());
    }

    private void milestone(
            List<Event> events, TransitionRun run, String phase, String status, Instant at) {
        if (at != null
                && run.getTimelineEvents().stream()
                        .noneMatch(event -> event.getPhase().equals(phase)))
            events.add(
                    new Event(
                            run.getId() + ":" + phase,
                            0,
                            phase,
                            status,
                            run.getTargetInstanceId(),
                            at,
                            at,
                            null,
                            "CONTROLLER"));
    }

    private void addAgentStages(List<Event> events, TransitionRun run) {
        Instant recordedAt = run.getEvidenceRecordedAt();
        try {
            if (run.getEvidenceJson() == null) return;
            var root = json.readTree(run.getEvidenceJson());
            if (root == null
                    || !root.path("stages").isObject()
                    || !matchesIdentity(root, "transitionId", run.getId())
                    || !matchesIdentity(root, "sourceUuid", run.getSourceUuid())
                    || !matchesIdentity(root, "targetUuid", run.getTargetUuid())) return;
            var stages = root.path("stages");
            for (String phase : AGENT_STAGES) {
                if (!stages.path(phase).isTextual()) continue;
                try {
                    var at = Instant.parse(stages.path(phase).textValue());
                    events.add(
                            new Event(
                                    run.getId() + ":AGENT:" + phase,
                                    0,
                                    phase,
                                    stageStatus(phase),
                                    stageTarget(run, phase),
                                    at,
                                    recordedAt,
                                    root.path("stageDetails").path(phase).isTextual()
                                            ? root.path("stageDetails").path(phase).textValue()
                                            : null,
                                    "AGENT"));
                } catch (java.time.format.DateTimeParseException ignored) {
                    // 잘못된 단계 하나가 다른 저장 근거의 조회를 막지 않도록 제외합니다.
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // 이전 버전 또는 손상된 근거 JSON은 실행 시각으로 해석하지 않습니다.
        }
    }

    /** 전환과 양쪽 서버의 식별자가 일치하는 결과에서 공개 가능한 진단 필드만 반환합니다. */
    private Map<String, Object> resultEvidence(TransitionRun run) {
        var fields = new LinkedHashMap<String, Object>();
        try {
            if (run.getEvidenceJson() == null) return fields;
            var root = json.readTree(run.getEvidenceJson());
            if (root == null
                    || !matchesIdentity(root, "transitionId", run.getId())
                    || !matchesIdentity(root, "sourceUuid", run.getSourceUuid())
                    || !matchesIdentity(root, "targetUuid", run.getTargetUuid())) return fields;
            for (String key : BOOLEAN_EVIDENCE) {
                if (root.path(key).isBoolean()) fields.put(key, root.path(key).booleanValue());
            }
            for (String key : TEXT_EVIDENCE) {
                if (root.path(key).isTextual()) fields.put(key, root.path(key).textValue());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // 해석할 수 없는 결과는 원문을 공개하지 않고 기존 이벤트만 제공합니다.
        }
        return fields;
    }

    private boolean matchesIdentity(
            com.fasterxml.jackson.databind.JsonNode evidence, String field, String expected) {
        return expected != null
                && !expected.isBlank()
                && evidence.path(field).isTextual()
                && expected.equals(evidence.path(field).textValue());
    }

    private String stageStatus(String phase) {
        if (phase.endsWith("STARTED")) return "STARTED";
        if (phase.endsWith("ABORTED")) return "ABORTED";
        if (phase.endsWith("EXCEEDED")) return "EXCEEDED";
        return "COMPLETED";
    }

    private String stageTarget(TransitionRun run, String phase) {
        if (phase.startsWith("WRITE_")
                || phase.equals("SOURCE_FENCED")
                || phase.equals("FINAL_GTID_VERIFIED")) return run.getSourceInstanceId();
        if (phase.startsWith("ROUTING_") || phase.equals("RECONCILED")) return null;
        return run.getTargetInstanceId();
    }
}
