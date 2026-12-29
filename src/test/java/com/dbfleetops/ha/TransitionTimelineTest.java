package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@SpringBootTest
@AutoConfigureMockMvc
class TransitionTimelineTest {
    @Autowired EntityManager em;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void automaticDecisionSurvivesLaterObservationsAndReload() throws Exception {
        var incident =
                new com.dbfleetops.ha.domain.FailureIncident("cluster", 1, 1, "직접 접속·서비스 경로 연속 실패");
        incident.attachJob(1L, com.dbfleetops.ha.domain.HAPolicy.defaults(true));
        var decisionAt = incident.getJobDecisionAt();
        incident.observe("현재 정상");
        assertThat(incident.getJobDecisionReason()).isEqualTo("직접 접속·서비스 경로 연속 실패");
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.recordDecision(incident.getJobDecisionReason(), decisionAt);
                            run.recordDecision("나중에 바뀐 사유", java.time.Instant.now());
                            run.blocked("원본 종료", null);
                        });
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase"))
                .containsExactly("FAILOVER_DECISION", "REQUESTED", "BLOCKED");
        assertThat(events.get(0).path("reason").asText()).isEqualTo("직접 접속·서비스 경로 연속 실패");
    }

    @Test
    void lifecycleSurvivesReloadAndDeduplicatesRepeatedReports() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.beginMutation();
                            run.beginMutation();
                            run.requireInspection("점검", "{}");
                            run.requireInspection("점검", "{}");
                            run.restored("{}");
                            run.protectionPending("백업 대기");
                            run.protectionPending("백업 대기");
                            run.protectionRestored();
                            run.protectionRestored();
                        });
        var view = timeline("cluster", id);
        assertThat(view.path("coverage").asText()).isEqualTo("RECORDED");
        assertThat(view.path("events").findValuesAsText("phase"))
                .containsExactly(
                        "REQUESTED",
                        "EXECUTING",
                        "REQUIRES_INSPECTION",
                        "SERVICE_RESTORED",
                        "PROTECTION_PENDING",
                        "PROTECTION_PENDING",
                        "PROTECTION_RESTORED");
        assertThat(view.path("sourceInstanceId").asText()).isEqualTo("source");
        assertThat(view.path("targetInstanceId").asText()).isEqualTo("target");
    }

    @Test
    void returningToExecutionAfterBlockedIsANewLifecycleChange() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.beginMutation();
                            run.blocked("차단", null);
                            run.blocked("차단", null);
                            run.beginMutation();
                        });
        assertThat(timeline("cluster", id).path("events").findValuesAsText("phase"))
                .containsExactly("REQUESTED", "EXECUTING", "BLOCKED", "EXECUTING");
    }

    @Test
    void rolledBackStateDoesNotLeaveTimelineEvent() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            em.find(TransitionRun.class, id).blocked("차단", null);
                            em.flush();
                            tx.setRollbackOnly();
                        });
        assertThat(timeline("cluster", id).path("events").findValuesAsText("phase"))
                .containsExactly("REQUESTED");
    }

    @Test
    void readsOnlyAllowlistedValidAgentStageTimes() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx ->
                                em.find(TransitionRun.class, id)
                                        .requireInspection(
                                                "점검",
                                                evidence(
                                                        id,
                                                        """
{"stages":{"SOURCE_FENCED":"2026-01-02T03:04:05Z", "TARGET_PROMOTED":"bad",
"SECRET":"2026-01-02T03:04:06Z", "SERVICE_COMMITTED":{},
"WRITE_DRAIN_STARTED":"2026-01-02T03:04:01Z"},
"stageDetails":{"SOURCE_FENCED":"sourceUuid=source-uuid fenced=true"}}
""")));
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase"))
                .contains("SOURCE_FENCED", "WRITE_DRAIN_STARTED")
                .doesNotContain("TARGET_PROMOTED", "SECRET", "SERVICE_COMMITTED");
        for (JsonNode event : events) {
            if (event.path("phase").asText().equals("SOURCE_FENCED")) {
                assertThat(event.path("occurredAt").asText()).isEqualTo("2026-01-02T03:04:05Z");
                assertThat(event.path("evidenceSource").asText()).isEqualTo("AGENT");
                assertThat(event.path("reason").asText())
                        .isEqualTo("sourceUuid=source-uuid fenced=true");
            }
        }
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx ->
                                em.find(TransitionRun.class, id)
                                        .requireInspection("점검", "malformed"));
        assertThat(timeline("cluster", id).path("events").findValuesAsText("phase"))
                .containsExactly("REQUESTED", "REQUIRES_INSPECTION");
    }

    @Test
    void legacyRecordsExposeOnlyMilestonesWithStoredTimestamps() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            em.find(TransitionRun.class, id).blocked("차단", null);
                            em.flush();
                            em.createNativeQuery(
                                            "delete from transition_timeline_event where"
                                                    + " transition_id=:id")
                                    .setParameter("id", id)
                                    .executeUpdate();
                        });
        var view = timeline("cluster", id);
        assertThat(view.path("coverage").asText()).isEqualTo("LEGACY");
        assertThat(view.path("events").findValuesAsText("phase")).containsExactly("REQUESTED");
    }

    @Test
    void upgradedLegacyRunKeepsStoredMilestonesAfterNewProtectionEvents() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.restored("{}");
                            em.flush();
                            em.createNativeQuery(
                                            "delete from transition_timeline_event where"
                                                    + " transition_id=:id")
                                    .setParameter("id", id)
                                    .executeUpdate();
                        });
        var legacy = timeline("cluster", id);
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.protectionPending("백업 대기");
                            run.protectionRestored();
                        });
        var updated = timeline("cluster", id);
        assertThat(updated.path("coverage").asText()).isEqualTo("LEGACY");
        assertThat(updated.path("events").findValuesAsText("phase"))
                .containsExactly(
                        "REQUESTED",
                        "SERVICE_RESTORED",
                        "PROTECTION_PENDING",
                        "PROTECTION_RESTORED");
        assertThat(updated.path("events").get(0).path("occurredAt"))
                .isEqualTo(legacy.path("events").get(0).path("occurredAt"));
        assertThat(updated.path("events").get(1).path("occurredAt"))
                .isEqualTo(legacy.path("events").get(1).path("occurredAt"));
    }

    @Test
    void changedEvidenceKeepsActualIngestionTimeWithoutRepeatingLifecycle() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> em.find(TransitionRun.class, id).requireInspection("점검", "{}"));
        var before = java.time.Instant.now();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx ->
                                em.find(TransitionRun.class, id)
                                        .requireInspection(
                                                "점검",
                                                evidence(
                                                        id,
                                                        "{\"stages\":{\"SOURCE_FENCED\":\"2026-01-02T03:04:05Z\"}}")));
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase"))
                .containsExactly("REQUESTED", "REQUIRES_INSPECTION", "SOURCE_FENCED");
        assertThat(java.time.Instant.parse(events.get(2).path("recordedAt").asText()))
                .isAfterOrEqualTo(before);
    }

    @Test
    void preservesControllerRecordingOrderWhenWallClockMovesBackwards() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            em.find(TransitionRun.class, id).blocked("차단", null);
                            em.flush();
                            em.createNativeQuery(
                                            "update transition_timeline_event set"
                                                    + " occurred_at='2030-01-01 00:00:00' where"
                                                    + " transition_id=:id and event_sequence=0")
                                    .setParameter("id", id)
                                    .executeUpdate();
                        });
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase")).containsExactly("REQUESTED", "BLOCKED");
        assertThat(events.get(0).path("sequence").asInt()).isEqualTo(1);
        assertThat(events.get(1).path("sequence").asInt()).isEqualTo(2);
        assertThat(java.time.Instant.parse(events.get(0).path("occurredAt").asText()))
                .isAfter(java.time.Instant.parse(events.get(1).path("occurredAt").asText()));
    }

    @Test
    void mapsSourceProxyAndPitrStagesWithoutInventingCrossSourceChronology() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx ->
                                em.find(TransitionRun.class, id)
                                        .requireInspection(
                                                "점검",
                                                evidence(
                                                        id,
                                                        """
{"stages":{
"SOURCE_FENCED":"2026-01-02T03:04:01Z",
"FINAL_GTID_VERIFIED":"2026-01-02T03:04:02Z",
"WRITE_DRAIN_STARTED":"2026-01-02T03:04:03Z",
"WRITE_DRAIN_ABORTED":"2026-01-02T03:04:04Z",
"WRITE_PAUSE_STARTED":"2026-01-02T03:04:05Z",
"WRITE_PAUSE_BUDGET_EXCEEDED":"2026-01-02T03:04:06Z",
"RECONCILED":"2026-01-02T03:04:07Z",
"ROUTING_APPLIED":"2026-01-02T03:04:08Z",
"ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS":"2026-01-02T03:04:09Z",
"TARGET_PROMOTED":"2026-01-02T03:04:10Z",
"SERVICE_COMMITTED":"2026-01-02T03:04:11Z",
"PITR_APPROVAL_VERIFIED":"2026-01-02T03:04:12Z"}}
""")));
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase"))
                .containsExactly(
                        "REQUESTED",
                        "REQUIRES_INSPECTION",
                        "WRITE_DRAIN_STARTED",
                        "WRITE_DRAIN_ABORTED",
                        "WRITE_PAUSE_STARTED",
                        "WRITE_PAUSE_BUDGET_EXCEEDED",
                        "FINAL_GTID_VERIFIED",
                        "SOURCE_FENCED",
                        "PITR_APPROVAL_VERIFIED",
                        "TARGET_PROMOTED",
                        "ROUTING_APPLIED",
                        "ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS",
                        "SERVICE_COMMITTED",
                        "RECONCILED");
        for (JsonNode event : events) {
            String phase = event.path("phase").asText();
            if (phase.startsWith("WRITE_")
                    || phase.equals("SOURCE_FENCED")
                    || phase.equals("FINAL_GTID_VERIFIED")) {
                assertThat(event.path("targetInstanceId").asText()).isEqualTo("source");
            }
            if (phase.startsWith("ROUTING_")) {
                assertThat(event.path("targetInstanceId").isNull()).isTrue();
                assertThat(event.path("reason").isNull()).isTrue();
            }
            if (phase.equals("TARGET_PROMOTED") || phase.equals("PITR_APPROVAL_VERIFIED")) {
                assertThat(event.path("targetInstanceId").asText()).isEqualTo("target");
            }
            if (phase.equals("WRITE_PAUSE_BUDGET_EXCEEDED")) {
                assertThat(event.path("status").asText()).isEqualTo("EXCEEDED");
            }
        }
    }

    @Test
    void rejectsAgentStagesWithMissingOrForeignTransitionIdentity() throws Exception {
        for (String field :
                java.util.List.of("transitionId", "sourceUuid", "targetUuid", "missing")) {
            String id = create();
            var payload = json.createObjectNode();
            if (!field.equals("missing")) {
                payload.put("transitionId", field.equals("transitionId") ? "foreign" : id);
                payload.put("sourceUuid", field.equals("sourceUuid") ? "foreign" : "source-uuid");
                payload.put("targetUuid", field.equals("targetUuid") ? "foreign" : "target-uuid");
            }
            payload.putObject("stages").put("SOURCE_FENCED", "2026-01-02T03:04:05Z");
            new TransactionTemplate(transactions)
                    .executeWithoutResult(
                            tx ->
                                    em.find(TransitionRun.class, id)
                                            .requireInspection("신원 불일치", payload.toString()));
            assertThat(timeline("cluster", id).path("events").findValuesAsText("phase"))
                    .containsExactly("REQUESTED", "REQUIRES_INSPECTION");
        }
    }

    @Test
    void rejectsTransitionOutsideRequestedCluster() throws Exception {
        mvc.perform(get("/api/clusters/other/transitions/{id}/timeline", create()))
                .andExpect(status().isNotFound());
    }

    @Test
    void existingTransitionJsonDoesNotExposeEvents() {
        var run = run(UUID.randomUUID().toString());
        var before = json.valueToTree(run);
        assertThat(before.size()).isEqualTo(28);
        assertThat(before.path("strategy").asText()).isEqualTo("LOSSLESS");
        assertThat(before.path("dataLossPossible").asBoolean()).isFalse();
        assertThat(before.has("timelineEvents")).isFalse();
    }

    @Test
    void exposesOnlyTypedDiagnosticFieldsFromMatchingEvidence() throws Exception {
        String id = create();
        String payload =
                evidence(
                        id,
                        """
                        {"stages":{}, "fenced":true,"dataLossPossible":false,"finalGtid":"",
                         "verified":"true","password":"secret","unknown":"hidden"}
                        """);
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> em.find(TransitionRun.class, id).requireInspection("진단", payload));
        var fields = timeline("cluster", id).path("evidence");
        assertThat(fields.path("fenced").asBoolean()).isTrue();
        assertThat(fields.path("dataLossPossible").isBoolean()).isTrue();
        assertThat(fields.path("dataLossPossible").asBoolean()).isFalse();
        assertThat(fields.path("finalGtid").asText()).isEmpty();
        assertThat(fields.has("password")).isFalse();
        assertThat(fields.has("unknown")).isFalse();
        assertThat(fields.has("verified")).isFalse();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx ->
                                em.find(TransitionRun.class, id)
                                        .requireInspection(
                                                "다른 서버",
                                                payload.replace("source-uuid", "foreign")));
        assertThat(timeline("cluster", id).path("evidence").size()).isZero();
    }

    @Test
    void candidateDecisionRemainsAvailableAfterReload() throws Exception {
        String id = create();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        tx -> {
                            var run = em.find(TransitionRun.class, id);
                            run.recordCandidateDecision(
                                    "CANDIDATE_CHECK",
                                    "REJECTED",
                                    "replica-a",
                                    "관측 만료",
                                    java.time.Instant.now());
                            run.recordCandidateDecision(
                                    "ELECTION_BLOCKED",
                                    "BLOCKED",
                                    null,
                                    "전체 후보 확인 불가",
                                    java.time.Instant.now());
                        });
        var events = timeline("cluster", id).path("events");
        assertThat(events.findValuesAsText("phase"))
                .contains("CANDIDATE_CHECK", "ELECTION_BLOCKED");
        assertThat(events.findValuesAsText("reason")).contains("관측 만료", "전체 후보 확인 불가");
        assertThat(events.findValuesAsText("targetInstanceId")).contains("replica-a");
    }

    private String evidence(String id, String payload) {
        return payload.replace(
                "\"stages\":",
                "\"transitionId\":\""
                        + id
                        + "\",\"sourceUuid\":\"source-uuid\",\"targetUuid\":\"target-uuid\",\"stages\":");
    }

    private String create() {
        String id = UUID.randomUUID().toString();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> em.persist(run(id)));
        return id;
    }

    private TransitionRun run(String id) {
        return new TransitionRun(
                id,
                "cluster",
                null,
                TransitionGate.Intent.HA_FAILOVER,
                "source",
                "source-uuid",
                "target",
                "target-uuid",
                1,
                1);
    }

    private JsonNode timeline(String cluster, String id) throws Exception {
        return json.readTree(
                mvc.perform(get("/api/clusters/{cluster}/transitions/{id}/timeline", cluster, id))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
    }
}
