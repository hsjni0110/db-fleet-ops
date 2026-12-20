package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.shared.application.required.AgentReader;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands.Command;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands.Outcome;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class RecoveryWorkCoordinator {

    private final RecoveryRunRepository runs;
    private final RecoveryWorkRepository works;
    private final ManagedDatabaseRepository databases;
    private final AgentReader agents;
    private final JobStore jobs;
    private final ObjectMapper json;
    private final Clock clock;
    private final RecoveryBackupSource backups;

    RecoveryWorkCoordinator(
            RecoveryRunRepository runs,
            RecoveryWorkRepository works,
            ManagedDatabaseRepository databases,
            AgentReader agents,
            JobStore jobs,
            ObjectMapper json,
            Clock clock,
            RecoveryBackupSource backups) {
        this.runs = runs;
        this.works = works;
        this.databases = databases;
        this.agents = agents;
        this.jobs = jobs;
        this.json = json;
        this.clock = clock;
        this.backups = backups;
    }

    ObjectNode request(Long databaseId, String action) {
        var database =
                databases
                        .findById(databaseId)
                        .orElseThrow(() -> new IllegalArgumentException("DB 미등록"));
        database.requireActive();
        state(database.getEngine() == DatabaseEngine.MYSQL, "MySQL 복구 전용");
        return json.createObjectNode()
                .put("databaseId", databaseId)
                .put("schema", database.getDatabaseName())
                .put("databaseName", database.getName())
                .put("host", database.getHost())
                .put("port", database.getPort())
                .put("action", action);
    }

    Long agent(Long databaseId) {
        var agentId = databases.findById(databaseId).orElseThrow().getAssignedAgentId();
        state(
                agentId != null && agents.findAgent(agentId).map(a -> a.online()).orElse(false),
                "DB 배정 Agent ONLINE 상태 필요");
        return agentId;
    }

    RecoveryWork enqueue(
            Long databaseId, Long agentId, Long runId, String action, ObjectNode input) {
        var work =
                works.save(new RecoveryWork(databaseId, agentId, runId, action, input.toString()));
        var job =
                jobs.save(
                        OperationJob.create(
                                JobType.RECOVERY,
                                databaseId,
                                "recovery",
                                UUID.randomUUID().toString(),
                                "{\"recoveryWorkId\":" + work.getId() + "}",
                                LocalDateTime.now(clock)));
        work.attach(job.getId());
        return work;
    }

    RecoveryRun load(Long databaseId, Long runId) {
        return runs.findLockedById(runId)
                .filter(r -> r.getDatabaseId().equals(databaseId))
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "DB·복구 작업 불일치"));
    }

    void reconcile(RecoveryWork work) {
        if (!work.getStatus().equals("PENDING")) return;
        jobs.findById(work.getJobId())
                .ifPresent(
                        job -> {
                            if (List.of(JobStatus.FAILED, JobStatus.TIMED_OUT, JobStatus.CANCELLED)
                                    .contains(job.getStatus())) {
                                String message = "Agent Task 실패 · 실행 상태·연결 확인 필요";
                                work.failed(message);
                                if (work.getRunId() != null) {
                                    var run = load(work.getDatabaseId(), work.getRunId());
                                    if (Objects.equals(run.getJobId(), work.getJobId())
                                            && run.running()) run.fail(message);
                                }
                            }
                        });
    }

    void requireBinding(RecoveryRun run) {
        state(!run.isArtifactsReleased(), "백업 참조가 해제된 계획입니다.");
        state(
                run.getAgentId() != null
                        && Objects.equals(agent(run.getDatabaseId()), run.getAgentId()),
                "DB 배정 Agent 변경 · 계획 재생성 필요");
    }

    RecoveryRun queue(RecoveryRun run, String action) {
        var request = request(run.getDatabaseId(), action).put("candidateId", run.getCandidateId());
        request.set("plan", read(run.getPlanJson()));
        request.set("backup", read(run.getPlanJson()).path("backupSource"));
        var work = enqueue(run.getDatabaseId(), run.getAgentId(), run.getId(), action, request);
        run.attachJob(work.getJobId());
        return run;
    }

    Command start(Long jobId) {
        var work = works.findByJobId(jobId).orElseThrow();
        state(work.getStatus().equals("PENDING"), "복구 작업 종료 상태");
        state(bindingMatches(work), "DB 연결 또는 검증 규칙 변경");
        return new Command(work.getAgentId(), work.getAction(), work.getRequestJson());
    }

    Outcome complete(Long jobId, String action, String resultJson) {
        var work = works.findByJobId(jobId).orElseThrow();
        state(work.getStatus().equals("PENDING"), "복구 결과 중복 반영 차단");
        var response = read(resultJson);
        if (work.getRunId() == null) {
            state(action.equals(work.getAction()), "복구 분석 Task 불일치");
            if (response.hasNonNull("error")) {
                work.failed(response.path("error").asText());
                return new Outcome(null, false, work.getMessage());
            }
            work.completed(resultJson);
            if (work.getAction().equals("catalog"))
                backups.release(
                        read(work.getRequestJson()).path("backup"), "preparation-" + work.getId());
            return new Outcome(null, true, "복구 분석 완료");
        }
        var run = load(work.getDatabaseId(), work.getRunId());
        state(Objects.equals(run.getJobId(), jobId), "이전 복구 Job 결과 차단");
        if (response.hasNonNull("error")) {
            if (response.path("invalidated").asBoolean())
                run.invalidate(response.path("error").asText());
            else run.fail(response.path("error").asText());
            work.failed(run.getSummary());
            return new Outcome(null, false, run.getSummary());
        }
        if (!bindingMatches(work)) {
            run.invalidate("DB 배정 Agent 변경 · 계획 재생성 필요");
            work.failed(run.getSummary());
            return new Outcome(null, false, run.getSummary());
        }
        state(run.getCandidateId().equals(response.path("candidateId").asText()), "복구 인스턴스 불일치");
        if (action.equals("restore")) {
            run.replaying();
            return next(work, "replay");
        }
        if (action.equals("replay")) {
            run.verifying();
            return next(work, "verify");
        }
        state(action.equals("verify"), "복구 Task 유형 불일치");
        var checks =
                json.convertValue(
                        response.path("checks"), new TypeReference<List<RecoveryRun.Check>>() {});
        if (run.getStatus().equals("APPROVING"))
            run.finishApproval(
                    response.path("candidateId").asText(),
                    response.path("fingerprint").asText(),
                    checks);
        else
            run.complete(
                    response.path("candidateId").asText(),
                    response.path("fingerprint").asText(),
                    checks);
        work.completed(resultJson);
        return new Outcome(
                null, List.of("PASSED", "APPROVED").contains(run.getStatus()), run.getSummary());
    }

    boolean bindingMatches(RecoveryWork work) {
        try {
            var current = request(work.getDatabaseId(), work.getAction());
            var saved = read(work.getRequestJson());
            return Objects.equals(
                            databases
                                    .findById(work.getDatabaseId())
                                    .orElseThrow()
                                    .getAssignedAgentId(),
                            work.getAgentId())
                    && current.path("databaseName").equals(saved.path("databaseName"))
                    && current.path("schema").equals(saved.path("schema"))
                    && backups.rulesMatch(work.getDatabaseId(), saved.path("backup").path("rules"))
                    && current.path("host").equals(saved.path("host"))
                    && current.path("port").equals(saved.path("port"));
        } catch (IllegalStateException | IllegalArgumentException e) {
            return false;
        }
    }

    Outcome next(RecoveryWork work, String action) {
        var request = (ObjectNode) read(work.getRequestJson());
        request.put("action", action);
        return new Outcome(new Command(work.getAgentId(), action, request.toString()), true, "");
    }

    JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception e) {
            throw new IllegalStateException("복구 작업 JSON 오류", e);
        }
    }

    RecoveryRun synchronize(Long databaseId, Long runId) {
        return synchronize(load(databaseId, runId));
    }

    RecoveryRun synchronize(RecoveryRun run) {
        if ("SWITCHED".equals(run.getStatus())) return run;
        if (run.getJobId() != null)
            works.findByJobId(run.getJobId())
                    .ifPresent(
                            work -> {
                                reconcile(work);
                                if (!run.running() && !bindingMatches(work))
                                    run.invalidate("DB 연결 또는 검증 규칙 변경 · 계획 재생성 필요");
                            });
        if (run.getAgentId() == null && !run.getStatus().equals("STALE"))
            run.invalidate("이전 실행 경로 · 계획 재생성 필요");
        return run;
    }
}
