package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.shared.application.required.AgentReader;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands;
import com.dbfleetops.recovery.application.required.RecoveryServiceTransitions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.List;

/** 복구 준비와 실행, 저장된 상태 조회를 제공하는 애플리케이션 경계입니다. */
@Service
@Transactional
public class RecoveryService implements RecoveryCommands {
    private final RecoveryRunRepository runs;
    private final RecoveryWorkRepository works;
    private final RecoveryWorkCoordinator coordinator;
    private final RecoveryPreparation preparations;
    private final com.dbfleetops.topology.application.TopologyService topology;
    private final ObjectMapper json;
    private final Clock clock;
    private final RecoveryServiceTransitions transitions;

    public RecoveryService(
            RecoveryRunRepository runs,
            RecoveryWorkRepository works,
            ManagedDatabaseRepository databases,
            AgentReader agents,
            JobStore jobs,
            ObjectMapper json,
            Clock clock,
            RecoveryBackupSource backups,
            com.dbfleetops.topology.application.TopologyService topology,
            RecoveryServiceTransitions transitions) {
        this.transitions = transitions;
        this.topology = topology;
        this.json = json;
        this.clock = clock;
        this.runs = runs;
        this.works = works;
        coordinator =
                new RecoveryWorkCoordinator(
                        runs, works, databases, agents, jobs, json, clock, backups);
        preparations = new RecoveryPreparation(runs, works, json, backups, coordinator);
    }

    /** 복구 작업을 생성할 때 입력값과 승인 토큰은 성공한 계획 분석 결과와 일치해야 합니다. */
    public record PlanRequest(
            String purpose,
            String incidentAt,
            String requestId,
            String approvalToken,
            List<String> excludedTransactions) {
        public PlanRequest(
                String purpose, String incidentAt, String requestId, String approvalToken) {
            this(purpose, incidentAt, requestId, approvalToken, List.of());
        }
    }

    /** 백업 목록 분석을 대기열에 등록하고 준비 작업 ID와 초기 상태를 반환합니다. */
    public JsonNode catalog(Long databaseId) {
        return preparations.catalog(databaseId);
    }

    /** 복구 계획 분석을 대기열에 등록합니다. 분석이 성공하면 복구 작업 생성에 필요한 토큰을 제공합니다. */
    public JsonNode preview(Long databaseId, PlanRequest input) {
        return preparations.preview(databaseId, input);
    }

    /** 준비 작업과 Job의 상태를 변경하지 않고 가장 최근에 저장된 준비 상태를 조회합니다. */
    @Transactional(readOnly = true)
    public JsonNode preparation(Long databaseId, Long preparationId) {
        return preparations.preparation(databaseId, preparationId);
    }

    /** 계획 분석 토큰과 입력값, 현재 DB 연결 정보가 여전히 일치할 때만 복구 계획을 저장합니다. */
    public RecoveryRun create(Long databaseId, PlanRequest input) {
        return preparations.create(databaseId, input);
    }

    /** 쓰기 잠금을 잡거나 상태를 갱신하지 않고 해당 DB에 속한 복구 작업을 조회합니다. */
    @Transactional(readOnly = true)
    public RecoveryRun get(Long databaseId, Long runId) {
        return runs.findById(runId)
                .filter(run -> run.getDatabaseId().equals(databaseId))
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "DB·복구 작업 불일치"));
    }

    /** 저장된 최신 복구 작업 30개를 반환합니다. Job 실패와 변경된 DB 연결 정보의 반영은 별도 스케줄러가 수행합니다. */
    @Transactional(readOnly = true)
    public List<RecoveryRun> history(Long databaseId) {
        coordinator.request(databaseId, "history");
        return runs.findTop30ByDatabaseIdOrderByCreatedAtDesc(databaseId);
    }

    /** 명령 실행이나 주기적 갱신에 앞서 복구 작업의 쓰기 잠금을 잡고 Job 실패와 DB 연결 정보 변경을 반영합니다. */
    public RecoveryRun synchronize(Long databaseId, Long runId) {
        return coordinator.synchronize(databaseId, runId);
    }

    /** 주기적 갱신 대상 복구 작업이 여전히 존재하면 상태를 갱신합니다. 각 호출은 독립적으로 커밋합니다. */
    public void synchronizeRun(Long runId) {
        runs.findLockedById(runId).ifPresent(coordinator::synchronize);
    }

    /** 연결된 Job이 실패, 시간 초과 또는 취소 상태이면 준비 작업의 실패를 저장합니다. */
    public void synchronizePreparation(Long preparationId) {
        works.findById(preparationId)
                .filter(work -> work.getRunId() == null)
                .ifPresent(coordinator::reconcile);
    }

    /** 계획된 복구 작업을 비동기로 시작합니다. 이미 실행 중인 작업은 그대로 반환합니다. */
    public RecoveryRun execute(Long databaseId, Long runId) {
        var run = coordinator.synchronize(databaseId, runId);
        coordinator.requireBinding(run);
        if (run.running()) return run;
        run.start();
        return coordinator.queue(run, "restore");
    }

    /** 새 복구 후보 ID를 발급해 실행이 끝난 후보를 비동기로 다시 복구합니다. */
    public RecoveryRun retry(Long databaseId, Long runId) {
        var run = coordinator.synchronize(databaseId, runId);
        coordinator.requireBinding(run);
        if (run.running()) return run;
        run.rebuild();
        return coordinator.queue(run, "restore");
    }

    /** 재검증 가능한 후보의 검사를 대기열에 등록합니다. 검증은 비동기로 완료됩니다. */
    public RecoveryRun reverify(Long databaseId, Long runId) {
        var run = coordinator.synchronize(databaseId, runId);
        coordinator.requireBinding(run);
        run.reverify();
        return coordinator.queue(run, "verify");
    }

    /** 검증을 통과한 서비스 재개 후보의 승인 검사를 대기열에 등록합니다. */
    public RecoveryRun approve(Long databaseId, Long runId) {
        var run = coordinator.synchronize(databaseId, runId);
        coordinator.requireBinding(run);
        state(run.getPurpose().equals("RESUME_SERVICE"), "전환 승인 대상 아님");
        transitions.captureApproval(run);
        run.beginApproval();
        return coordinator.queue(run, "verify");
    }

    /** 현재 승인을 고정한 전환 요청을 기존 Job 실행 경로에 등록한다. */
    public RecoveryServiceTransitions.Transition switchService(
            Long databaseId, Long runId, RecoveryServiceTransitions.Acceptance acceptance) {
        var run = coordinator.synchronize(databaseId, runId);
        state(
                "SWITCHED".equals(run.getStatus()) || run.hasCurrentApproval(clock.instant()),
                "전환 차단 · 승인 만료 · 다시 검증하고 승인하세요.");
        return transitions.request(run, acceptance);
    }

    /** 대기 작업의 DB 연결 정보가 여전히 일치하는지 확인한 뒤 첫 Agent 명령을 구성합니다. */
    @Override
    public Command start(Long jobId) {
        return coordinator.start(jobId);
    }

    /** Agent 결과 하나를 반영하고 다음 명령 또는 최종 복구 결과를 반환합니다. */
    @Override
    public Outcome complete(Long jobId, String action, String resultJson) {
        var outcome = coordinator.complete(jobId, action, resultJson);
        if ("restore".equals(action)) {
            try {
                var result = json.readTree(resultJson);
                // 이전 Agent 결과에는 resource가 없으므로 기존 이력은 그대로 유지한다.
                if (result.has("resource")) {
                    var work = works.findByJobId(jobId).orElseThrow();
                    var run = runs.findById(work.getRunId()).orElseThrow();
                    topology.recordRecovery(
                            work.getAgentId(),
                            run.getCandidateId(),
                            json.treeToValue(
                                    result.get("resource"),
                                    com.dbfleetops.topology.application.TopologyService
                                            .RecoveryResource.class));
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalArgumentException("복구 자원 결과 형식 오류", e);
            }
        }
        return outcome;
    }
}
