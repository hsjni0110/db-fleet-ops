package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.recovery.RecoveryService.PlanRequest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

final class RecoveryPreparation {
    private final RecoveryRunRepository runs;
    private final RecoveryWorkRepository works;
    private final ObjectMapper json;
    private final RecoveryBackupSource backups;
    private final RecoveryWorkCoordinator coordinator;

    RecoveryPreparation(
            RecoveryRunRepository runs,
            RecoveryWorkRepository works,
            ObjectMapper json,
            RecoveryBackupSource backups,
            RecoveryWorkCoordinator coordinator) {
        this.runs = runs;
        this.works = works;
        this.json = json;
        this.backups = backups;
        this.coordinator = coordinator;
    }

    JsonNode catalog(Long databaseId) {
        var assignedAgentId = coordinator.agent(databaseId);
        var request = coordinator.request(databaseId, "catalog");
        request.set("backup", backups.latest(databaseId, assignedAgentId));
        return enqueue(databaseId, assignedAgentId, "catalog", request);
    }

    JsonNode preview(Long databaseId, PlanRequest input) {
        state(
                input != null
                        && input.purpose() != null
                        && List.of("INSPECT", "CORRECT_CURRENT", "RESUME_SERVICE")
                                .contains(input.purpose()),
                "복구 목적 필수");
        state(input.incidentAt() != null, "복구 시각 필수");
        var request =
                coordinator
                        .request(databaseId, "plan")
                        .put("purpose", input.purpose())
                        .put("incidentAt", input.incidentAt())
                        .put("requestId", "");
        request.set(
                "excludedTransactions",
                json.valueToTree(
                        input.excludedTransactions() == null
                                ? List.of()
                                : input.excludedTransactions()));
        var assignedAgentId = coordinator.agent(databaseId);
        request.set("backup", backups.forTime(databaseId, assignedAgentId, input.incidentAt()));
        return enqueue(databaseId, assignedAgentId, "plan", request);
    }

    private JsonNode enqueue(Long databaseId, Long agentId, String action, ObjectNode request) {
        var backup = request.path("backup");
        if (backup.hasNonNull("collectedArchiveId"))
            request.put("archiveId", backup.path("collectedArchiveId").asText());
        var work = coordinator.enqueue(databaseId, agentId, null, action, request);
        backups.pin(backup, "preparation-" + work.getId());
        return view(work);
    }

    JsonNode preparation(Long databaseId, Long preparationId) {
        var work =
                works.findById(preparationId)
                        .filter(w -> w.getDatabaseId().equals(databaseId) && w.getRunId() == null)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return view(work);
    }

    private JsonNode view(RecoveryWork work) {
        var result =
                json.createObjectNode()
                        .put("preparationId", work.getId())
                        .put("status", work.getStatus());
        if (work.getMessage() != null) result.put("message", work.getMessage());
        if (work.getResultJson() != null) {
            var data = coordinator.read(work.getResultJson());
            if (work.getAction().equals("plan"))
                ((ObjectNode) data)
                        .put("approvalToken", work.getToken())
                        .put("preparationId", work.getId());
            result.set("result", data);
        }
        return result;
    }

    RecoveryRun create(Long databaseId, PlanRequest input) {
        state(
                input != null && input.approvalToken() != null && !input.approvalToken().isBlank(),
                "계획 분석 결과 토큰 필수");
        var work =
                works.findByToken(input.approvalToken())
                        .orElseThrow(() -> new IllegalStateException("계획 분석 결과 미확인"));
        state(
                work.getDatabaseId().equals(databaseId)
                        && work.getAction().equals("plan")
                        && work.getStatus().equals("SUCCEEDED"),
                "DB·복구 계획 불일치");
        state(coordinator.bindingMatches(work), "DB 연결 또는 검증 규칙 변경 · 계획 재생성 필요");
        var plan = coordinator.read(work.getResultJson());
        state(
                plan.path("excludedTransactions")
                        .equals(
                                json.valueToTree(
                                        input.excludedTransactions() == null
                                                ? List.of()
                                                : input.excludedTransactions())),
                "제외 트랜잭션 변경 · 계획 재생성 필요");
        state(
                plan.path("purpose").asText().equals(input.purpose())
                        && plan.path("incidentAt").asText().equals(input.incidentAt())
                        && plan.path("requestId")
                                .asText()
                                .equals(input.requestId() == null ? "" : input.requestId()),
                "복구 계획 변경 · 계획 재생성 필요");
        state(plan.path("blockers").isArray() && plan.path("blockers").isEmpty(), "트랜잭션 판단 필요");
        var run =
                new RecoveryRun(
                        databaseId,
                        input.purpose(),
                        plan.toString(),
                        json.convertValue(
                                plan.path("expectations"),
                                new TypeReference<Map<String, String>>() {}));
        run.bindAgent(work.getAgentId());
        var saved = runs.save(run);
        backups.pin(plan.path("backupSource"), "run-" + saved.getId());
        backups.release(plan.path("backupSource"), "preparation-" + work.getId());
        return saved;
    }
}
