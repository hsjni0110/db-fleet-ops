package com.dbfleetops.ha.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.application.TopologyService;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.*;

import jakarta.persistence.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

@Service
@Transactional
public class TransitionService {
    private final EntityManager em;
    private final ObjectMapper json;
    private final AgentRepository agents;
    private final HAObservationService observations;
    private final FailoverCoordinator coordinator;
    private final PitrTransitionService pitr;
    private final TransitionGate gate = new TransitionGate();

    public TransitionService(
            EntityManager em,
            ObjectMapper json,
            AgentRepository agents,
            HAObservationService observations,
            FailoverCoordinator coordinator,
            PitrTransitionService pitr) {
        this.pitr = pitr;
        this.em = em;
        this.json = json;
        this.agents = agents;
        this.observations = observations;
        this.coordinator = coordinator;
    }

    /** 요청 UUID, 후보 인스턴스 UUID와 운영자가 확인한 토폴로지 버전입니다. */
    public record SwitchoverRequest(
            String requestId, String targetInstanceId, long topologyVersion) {}

    /** 클러스터를 잠그고 후보와 버전을 확인해 수동 전환 Job을 생성합니다. 동일 요청 ID는 동일 대상에만 재사용합니다. */
    public TransitionRun requestSwitchover(String clusterId, SwitchoverRequest request) {
        requireRequestIdentity(request);
        var cluster = cluster(clusterId);
        var existing = em.find(TransitionRun.class, request.requestId());
        if (existing != null) {
            if (!existing.getClusterId().equals(clusterId)
                    || existing.getIntent() != TransitionGate.Intent.PLANNED_SWITCHOVER
                    || !existing.getTargetInstanceId().equals(request.targetInstanceId())
                    || existing.getTopologyVersion() != request.topologyVersion()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "같은 요청 ID의 전환 대상 변경 불가");
            }
            return existing;
        }
        if (cluster.getTopologyVersion() != request.topologyVersion()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "클러스터 구성이 변경되었습니다. 새 상태를 확인하세요.");
        }
        var source = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        var candidate = em.find(ReplicaDeployment.class, request.targetInstanceId());
        var target = em.find(DatabaseInstance.class, request.targetInstanceId());
        requireSwitchoverCandidate(cluster, source, candidate, target);
        var job =
                OperationJob.create(
                        JobType.TRANSITION,
                        cluster.getPrimaryDatabaseId(),
                        "operator",
                        request.requestId(),
                        request.requestId(),
                        LocalDateTime.now());
        em.persist(job);
        em.flush();
        var run =
                new TransitionRun(
                        request.requestId(),
                        clusterId,
                        job.getId(),
                        TransitionGate.Intent.PLANNED_SWITCHOVER,
                        source.getId(),
                        source.getServerUuid(),
                        target.getId(),
                        target.getServerUuid(),
                        cluster.getTopologyVersion(),
                        0);
        em.persist(run);
        return run;
    }

    private void requireRequestIdentity(SwitchoverRequest request) {
        try {
            if (request == null
                    || request.topologyVersion() < 1
                    || !UUID.fromString(request.requestId()).toString().equals(request.requestId())
                    || !UUID.fromString(request.targetInstanceId())
                            .toString()
                            .equals(request.targetInstanceId())) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "요청·후보 UUID와 토폴로지 버전이 필요합니다.");
        }
    }

    private void requireSwitchoverCandidate(
            DatabaseCluster cluster,
            DatabaseInstance source,
            ReplicaDeployment candidate,
            DatabaseInstance target) {
        if (source == null
                || candidate == null
                || target == null
                || !"FLEETOPS_MANAGED".equals(source.getOwnership())
                || !"FLEETOPS_MANAGED".equals(target.getOwnership())
                || !cluster.getId().equals(candidate.getClusterId())
                || !cluster.getHostId().equals(target.getHostId())
                || !cluster.getHostId().equals(source.getHostId())
                || !source.getServerUuid().equals(candidate.getSourceUuid())
                || !target.getServerUuid().equals(candidate.getServerUuid())
                || !Set.of("READY", "CATCHING_UP").contains(candidate.getState())
                || cluster.getProxyRuntimeId() == null) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "같은 클러스터의 관리형 전체 seed 후보와 접속점이 필요합니다.");
        }
    }

    /** 전환 근거를 준비하고 Agent 명령을 한 번 생성합니다. 거절 시 사유를, 이미 생성했거나 생성에 성공하면 null을 반환합니다. */
    public String start(OperationJob job) {
        var run = em.find(TransitionRun.class, job.getRequestPayload());
        if (run == null) {
            String rejection = initializeAutomaticTransition(job);
            if (rejection != null) {
                return rejection;
            }
            run = em.find(TransitionRun.class, job.getRequestPayload());
        }
        if (run.getTargetInstanceId() == null || "BLOCKED".equals(run.getState())) {
            return run.getReason();
        }
        if (hasTask(job.getId())) {
            return null;
        }
        return createTask(job, run);
    }

    private String initializeAutomaticTransition(OperationJob job) {
        var incident = em.find(FailureIncident.class, job.getRequestPayload());
        if (incident == null || !Objects.equals(incident.getJobId(), job.getId()))
            return "전환 요청 근거가 없습니다.";
        var cluster = cluster(incident.getClusterId());
        var policy = coordinator.policy(cluster.getId());
        var source = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        var candidates =
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:id and"
                                        + " r.state in ('READY','CATCHING_UP') order by r.id",
                                ReplicaDeployment.class)
                        .setParameter("id", cluster.getId())
                        .getResultList();
        if (source == null
                || candidates.isEmpty()
                || policy.version() != incident.getJobPolicyVersion()) {
            var blocked =
                    new TransitionRun(
                            incident.getId(),
                            cluster.getId(),
                            job.getId(),
                            TransitionGate.Intent.HA_FAILOVER,
                            cluster.getPrimaryInstanceId(),
                            source == null ? null : source.getServerUuid(),
                            null,
                            null,
                            incident.getTopologyVersion(),
                            incident.getJobPolicyVersion());
            blocked.snapshotStrategy(incident.getJobStrategy(), incident.isJobDataLossAccepted());
            blocked.recordDecision(incident.getJobDecisionReason(), incident.getJobDecisionAt());
            blocked.blocked(
                    policy.version() != incident.getJobPolicyVersion()
                            ? "자동 전환 정책 변경"
                            : "검증할 원본 신원 또는 전체 seed 후보가 없습니다.",
                    null);
            recordExcludedCandidates(blocked, candidates, Instant.now());
            blocked.recordCandidateDecision(
                    "ELECTION_BLOCKED", "BLOCKED", null, blocked.getReason(), Instant.now());
            incident.transitionStopped(true, blocked.getReason());
            em.persist(blocked);
            return blocked.getReason();
        }
        Instant electedAt = Instant.now();
        FailoverCandidateSelector.Selection selection = null;
        var candidate = candidates.getFirst();
        var evaluated = candidates;
        if (policy.strategy() == FailoverStrategy.BEST_EFFORT) {
            evaluated = currentCandidates(cluster.getId(), source.getServerUuid());
            selection =
                    new FailoverCandidateSelector(json)
                            .bestEffort(evaluated, source.getServerUuid(), electedAt);
            candidate = selection.selected();
        }
        var run =
                new TransitionRun(
                        incident.getId(),
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.HA_FAILOVER,
                        source.getId(),
                        source.getServerUuid(),
                        candidate == null ? null : candidate.getId(),
                        candidate == null ? null : candidate.getServerUuid(),
                        incident.getTopologyVersion(),
                        incident.getJobPolicyVersion());
        run.snapshotPolicy(policy);
        run.recordDecision(incident.getJobDecisionReason(), incident.getJobDecisionAt());
        em.persist(run);
        recordExcludedCandidates(run, evaluated, electedAt);
        if (selection != null) {
            for (var decision : selection.decisions()) {
                run.recordCandidateDecision(
                        decision.phase(),
                        decision.status(),
                        decision.instanceId(),
                        decision.reason(),
                        electedAt);
            }
            if (selection.rejection() != null) return block(run, selection.rejection());
        } else {
            for (var item : candidates) {
                run.recordCandidateDecision(
                        "CANDIDATE_CHECK",
                        "PASSED",
                        item.getId(),
                        "state=" + item.getState() + "; LOSSLESS 실행 후보; GTID 최신성 순위 비교 없음",
                        electedAt);
            }
            run.recordCandidateDecision(
                    "CANDIDATE_SELECTED",
                    "SELECTED",
                    candidate.getId(),
                    "LOSSLESS: READY/CATCHING_UP 후보 중 instanceId 오름차순 첫 후보; Agent에서 원본 최종 GTID"
                            + " 포함·Fencing 검증 후 승격",
                    electedAt);
        }
        return null;
    }

    private void recordExcludedCandidates(
            TransitionRun run, List<ReplicaDeployment> evaluated, Instant at) {
        var included =
                evaluated.stream()
                        .map(ReplicaDeployment::getId)
                        .collect(java.util.stream.Collectors.toSet());
        var all =
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:id order by"
                                        + " r.id",
                                ReplicaDeployment.class)
                        .setParameter("id", run.getClusterId())
                        .getResultList();
        for (var replica : all) {
            if (included.contains(replica.getId())) continue;
            String reason =
                    "state="
                            + replica.getState()
                            + " sourceUuid="
                            + replica.getSourceUuid()
                            + "; "
                            + (Objects.equals(run.getSourceUuid(), replica.getSourceUuid())
                                    ? "후보 상태 조건 미충족"
                                    : "현재 Primary의 Replica 아님");
            run.recordCandidateDecision(
                    "CANDIDATE_EXCLUDED", "EXCLUDED", replica.getId(), reason, at);
        }
    }

    /** 현재 원본의 모든 사본을 포함합니다. 확인할 수 없는 사본을 후보 집합에서 숨기지 않습니다. */
    private List<ReplicaDeployment> currentCandidates(String clusterId, String sourceUuid) {
        return em.createQuery(
                        "select r from ReplicaDeployment r where r.clusterId=:id and"
                                + " r.sourceUuid=:source and r.state not in"
                                + " ('STOPPED','RETIRED','PRIMARY') order by r.id",
                        ReplicaDeployment.class)
                .setParameter("id", clusterId)
                .setParameter("source", sourceUuid)
                .getResultList();
    }

    private boolean hasTask(Long jobId) {
        return !em.createQuery(
                        "select t.id from OperationTask t where t.operationJobId=:id", Long.class)
                .setParameter("id", jobId)
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    private String createTask(OperationJob job, TransitionRun run) {
        var cluster = transitionCluster(run);
        var source = em.find(InstanceDeployment.class, run.getSourceInstanceId());
        var candidate = em.find(ReplicaDeployment.class, run.getTargetInstanceId());
        if (source == null
                || (candidate == null && run.getIntent() != TransitionGate.Intent.PITR_CUTOVER))
            return block(run, "소유한 원본과 후보 실행 기록이 없습니다.");
        String approvalRejection = pitr.rejection(run, cluster);
        if (approvalRejection != null) return block(run, approvalRejection);
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        var credential =
                em.createQuery(
                                "select c from DatabaseCredential c where c.databaseId=:id",
                                DatabaseCredential.class)
                        .setParameter("id", database.getId())
                        .getSingleResult();
        var host = em.find(ManagedHost.class, cluster.getHostId());
        var parameters = taskParameters(run, cluster, source, candidate, database);
        var task =
                OperationTask.createForJob(
                        host.getAgentId(),
                        job.getId(),
                        credential.getId(),
                        OperationTaskType.MYSQL_TRANSITION,
                        encode(parameters));
        task.captureTarget(TopologyService.targetVersion(database), database.getInstanceId());
        em.persist(task);
        return null;
    }

    private Map<String, Object> taskParameters(
            TransitionRun run,
            DatabaseCluster cluster,
            InstanceDeployment source,
            ReplicaDeployment candidate,
            ManagedDatabase database) {
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("transitionId", run.getId());
        parameters.put("intent", run.getIntent().name());
        parameters.put("strategy", run.getStrategy().name());
        parameters.put("dataLossAccepted", run.isDataLossAccepted());
        if (run.getIntent() == TransitionGate.Intent.HA_FAILOVER
                && run.getStrategy() == FailoverStrategy.BEST_EFFORT) {
            parameters.put(
                    "candidates",
                    currentCandidates(cluster.getId(), run.getSourceUuid()).stream()
                            .map(
                                    replica ->
                                            Map.of(
                                                    "reference",
                                                    reference(
                                                            replica.getHostId(),
                                                            replica.getId(),
                                                            replica.getRuntimeId(),
                                                            replica.getJobId().toString()),
                                                    "serverUuid",
                                                    replica.getServerUuid()))
                            .toList());
        }
        parameters.put("clusterId", cluster.getId());
        parameters.put("topologyVersion", run.getTopologyVersion());
        parameters.put("sourceUuid", run.getSourceUuid());
        parameters.put("targetUuid", run.getTargetUuid());
        parameters.put(
                "source",
                reference(
                        source.getHostId(),
                        source.getId(),
                        source.getRuntimeId(),
                        source.getRuntimeCommandId()));
        if (run.getIntent() == TransitionGate.Intent.PITR_CUTOVER) {
            var target = em.find(DatabaseInstance.class, run.getTargetInstanceId());
            parameters.put(
                    "target",
                    reference(
                            target.getHostId(),
                            target.getId(),
                            target.getRuntimeRef(),
                            target.getId()));
            parameters.put("recovery", pitr.parameters(run));
        } else {
            parameters.put(
                    "target",
                    reference(
                            candidate.getHostId(),
                            candidate.getId(),
                            candidate.getRuntimeId(),
                            candidate.getJobId().toString()));
        }
        parameters.put("proxyRuntimeId", cluster.getProxyRuntimeId());
        parameters.put("databaseName", database.getDatabaseName());
        var accountPolicy = em.find(ServiceAccountPolicy.class, database.getId());
        if (accountPolicy != null) {
            if (!accountPolicy.isCompatible())
                throw new IllegalStateException(
                        "서비스 계정 권한 변경을 확인해야 합니다. SQL Editor에서 SHOW GRANTS를 실행해 확인하세요.");
            try {
                parameters.put(
                        "serviceGrants",
                        json.readValue(accountPolicy.getGrantsJson(), java.util.List.class));
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new IllegalStateException("저장된 서비스 권한 형식이 올바르지 않습니다.");
            }
        }
        var readCredential = em.find(ProvisioningCredential.class, cluster.getReadCredentialRef());
        if (readCredential == null) {
            throw new IllegalStateException("등록된 읽기 계정 참조가 없습니다.");
        }
        parameters.put("readUsername", readCredential.getUsername());
        return parameters;
    }

    /** 현재 승인·정책·DB 연결과 호스트 작업을 확인하고 원본·후보 예약을 확보합니다. 거절 사유 또는 허용 시 null을 반환합니다. */
    public String admit(OperationTask task, OperationJob job) {
        var run = em.find(TransitionRun.class, job.getRequestPayload());
        if (run == null
                || !Objects.equals(run.getJobId(), job.getId())
                || task.getTaskType() != OperationTaskType.MYSQL_TRANSITION) return "전환 명령 식별 불일치";
        var cluster = transitionCluster(run);
        String rejection = currentRejection(run, cluster, job);
        if (rejection != null) {
            run.blocked(rejection, null);
            return rejection;
        }
        if (hasPendingBackup(cluster, run)) {
            run.blocked("기존 백업 작업의 실제 종료 확인 후 전환을 다시 요청하세요.", null);
            return run.getReason();
        }
        if (!taskBindingMatches(task, job, run, cluster)) {
            return block(run, "명령 생성 이후 DB 연결 또는 물리 대상 변경");
        }
        var host = em.find(ManagedHost.class, cluster.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        if (!Objects.equals(host.getAgentId(), task.getAgentId())) return "전환 호스트 불일치";
        var reservations =
                em.createQuery(
                                "select r from OperationReservation r where r.hostId=:host",
                                OperationReservation.class)
                        .setParameter("host", host.getId())
                        .getResultList();
        var active =
                reservations.stream()
                        .filter(
                                r ->
                                        !r.isRetained()
                                                && (r.getTargetId()
                                                                .equals(run.getSourceInstanceId())
                                                        || r.getTargetId()
                                                                .equals(run.getTargetInstanceId())))
                        .map(r -> r.isUncertain() ? OperationKind.UNKNOWN : r.getKind())
                        .toList();
        if (!active.isEmpty()) {
            run.blocked("진행 중 작업의 실제 종료 확인 필요: " + active, null);
            return run.getReason();
        }
        var target = em.find(DatabaseInstance.class, run.getTargetInstanceId());
        if (target == null
                || !"FLEETOPS_MANAGED".equals(target.getOwnership())
                || !host.getId().equals(target.getHostId())) return "외부 후보 또는 다른 호스트 전환 금지";
        em.persist(
                new OperationReservation(
                        "task-" + task.getId(),
                        host.getId(),
                        run.getSourceInstanceId(),
                        OperationKind.TRANSITION,
                        ResourceRequirements.NONE));
        em.persist(
                new OperationReservation(
                        "task-" + task.getId() + "-target",
                        host.getId(),
                        run.getTargetInstanceId(),
                        OperationKind.TRANSITION,
                        ResourceRequirements.NONE));
        return null;
    }

    private boolean hasPendingBackup(DatabaseCluster cluster, TransitionRun run) {
        return !em.createQuery(
                        """
                        select j.id from OperationJob j
                        where j.jobType=:type and j.status in :states
                        and (j.targetDatabaseId=:database or j.expectedInstanceId in :instances)
                        """,
                        Long.class)
                .setParameter("type", JobType.BACKUP)
                .setParameter("states", Set.of(JobStatus.QUEUED, JobStatus.RUNNING))
                .setParameter("database", cluster.getPrimaryDatabaseId())
                .setParameter(
                        "instances", List.of(run.getSourceInstanceId(), run.getTargetInstanceId()))
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    /** Agent와 실행 시도를 인증하고 최신 전환 조건을 다시 검증한 뒤 변경 시작을 기록합니다. 취소·조건 변경은 HTTP 409로 거절합니다. */
    public void authorize(Long agentId, String token, Long taskId, int executionAttempt) {
        if (token == null
                || !agents.findById(agentId).map(agent -> agent.matchesToken(token)).orElse(false))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var task = em.find(OperationTask.class, taskId, LockModeType.PESSIMISTIC_WRITE);
        if (task == null
                || !agentId.equals(task.getAgentId())
                || task.getTaskType() != OperationTaskType.MYSQL_TRANSITION)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        task.validateCredentialAccess(executionAttempt, LocalDateTime.now());
        var job =
                em.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var run = em.find(TransitionRun.class, job.getRequestPayload());
        var cluster = transitionCluster(run);
        String rejection = currentRejection(run, cluster, job);
        if (rejection == null && !taskBindingMatches(task, job, run, cluster)) {
            rejection = "명령 생성 이후 DB 연결 또는 물리 대상 변경";
        }
        if (rejection != null || task.isCancellationRequested())
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, rejection == null ? "전환 취소" : rejection);
        run.beginMutation();
        var incident = em.find(FailureIncident.class, run.getId());
        if (incident != null) incident.beginMutation();
    }

    private String currentRejection(TransitionRun run, DatabaseCluster cluster, OperationJob job) {
        if (job.isCancellationRequested() || job.getStatus() != JobStatus.RUNNING)
            return "전환 실행권 취소";
        if (!cluster.getPrimaryInstanceId().equals(run.getSourceInstanceId())
                || cluster.getTopologyVersion() != run.getTopologyVersion()) return "전환 대상 토폴로지 변경";
        if (run.getIntent() == TransitionGate.Intent.HA_FAILOVER && !run.isMutationStarted()) {
            var policy = coordinator.policy(cluster.getId());
            var snapshot = observations.snapshot(cluster.getId(), policy);
            if (!policy.enabled()
                    || policy.version() != run.getPolicyVersion()
                    || !snapshot.assessment().automaticRequestAllowed())
                return "신선한 자동 전환 관측·정책 미충족";
        }
        return pitr.rejection(run, cluster);
    }

    /**
     * Job → 전환 → 복구(PITR만) → 클러스터 순서로 잠근 뒤 Agent 결과의 신원·승인·연결 근거를 검증합니다. 성공 보고만으로 복원을 인정하지 않으며, 복원
     * 반영 또는 차단·점검 필요 상태와 예약 처리를 같은 트랜잭션에 저장합니다. 이미 복원된 전환의 중복 결과는 상태를 변경하지 않습니다.
     */
    public void applyTaskResult(OperationTask task, boolean taskReportedSuccess) {
        var job =
                em.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var run =
                em.find(
                        TransitionRun.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (run == null || run.isServiceRestored()) return;
        var cluster = transitionCluster(run);
        var result = parse(task.getResultPayloadJson());
        var assessment = assessTaskResult(task, job, run, cluster, result, taskReportedSuccess);
        if (assessment.serviceRestored()) {
            applyRestoredResult(task, job, run, cluster, result);
        } else {
            applyStoppedResult(task, job, run, result, assessment);
        }
    }

    private record ResultAssessment(
            boolean serviceRestored, boolean confirmedNoMutation, String reason) {}

    /** Agent 성공 보고와 서비스 복원 근거를 구분하며, 이 단계에서는 저장 상태를 변경하지 않습니다. */
    private ResultAssessment assessTaskResult(
            OperationTask task,
            OperationJob job,
            TransitionRun run,
            DatabaseCluster cluster,
            JsonNode result,
            boolean taskReportedSuccess) {
        String reportedStrategy = result.path("strategy").asText();
        boolean strategyMatches =
                run.getStrategy().name().equals(reportedStrategy)
                        || run.getStrategy() == FailoverStrategy.LOSSLESS
                                && reportedStrategy.isEmpty();
        boolean matching =
                strategyMatches
                        && run.getId().equals(result.path("transitionId").asText())
                        && run.getSourceUuid().equals(result.path("sourceUuid").asText())
                        && run.getTargetUuid().equals(result.path("targetUuid").asText());
        String rejection =
                gate.rejection(
                        run.getIntent(),
                        new TransitionGate.Source(
                                result.path("fenced").asBoolean(),
                                !result.path("finalGtid").asText().isBlank()),
                        new TransitionGate.Candidate(
                                run.getTargetInstanceId(),
                                result.path("wholeSeedVerified").asBoolean(),
                                result.path("finalGtidIncluded").asBoolean(),
                                result.path("errantFree").asBoolean()),
                        pitr.approval(run, cluster, result),
                        pitr.completionTime(result) == null
                                ? Instant.now()
                                : pitr.completionTime(result));
        if (result.path("dataLossPossible").asBoolean()) {
            // 최종 GTID를 모르는 성공은 고정된 자동 전환 동의와 별도 근거를 모두 요구합니다.
            boolean accepted =
                    run.getIntent() == TransitionGate.Intent.HA_FAILOVER
                            && run.getStrategy() == FailoverStrategy.BEST_EFFORT
                            && run.isDataLossAccepted()
                            && "BEST_EFFORT".equals(result.path("strategy").asText())
                            && result.path("finalGtid").isTextual()
                            && result.path("finalGtid").asText().isEmpty()
                            && !result.path("finalGtidIncluded").asBoolean()
                            && !result.path("errantFree").asBoolean()
                            && result.path("fenced").asBoolean()
                            && result.path("wholeSeedVerified").asBoolean()
                            && result.path("candidateSetVerified").asBoolean()
                            && result.path("relayLogApplied").asBoolean();
            rejection = accepted ? null : "가용성 우선 전환 근거 미충족";
        }
        if (!taskReportedSuccess
                || !matching
                || !result.path("verified").asBoolean()
                || !result.path("serviceRestored").asBoolean()
                || rejection != null
                || !rebindTargetExists(run, cluster)
                || !taskBindingMatches(task, job, run, cluster)
                || cluster.getTopologyVersion() != run.getTopologyVersion()
                || !cluster.getPrimaryInstanceId().equals(run.getSourceInstanceId())) {
            boolean confirmedNoMutation =
                    taskReportedSuccess
                            && matching
                            && result.path("verified").asBoolean()
                            && !run.isMutationStarted()
                            && !result.path("mutationStarted").asBoolean();
            String reason = result.path("reason").asText("전환 종료 또는 실제 서비스 검증 미확인");
            return new ResultAssessment(false, confirmedNoMutation, reason);
        }
        return new ResultAssessment(true, false, null);
    }

    private void applyStoppedResult(
            OperationTask task,
            OperationJob job,
            TransitionRun run,
            JsonNode result,
            ResultAssessment assessment) {
        boolean confirmedNoMutation = assessment.confirmedNoMutation();
        String reason = assessment.reason();
        if (confirmedNoMutation) {
            run.blocked(reason, result.toString());
        } else {
            run.requireInspection(reason, result.toString());
        }
        if (job.getStatus() == JobStatus.RUNNING) {
            job.fail(
                    LocalDateTime.now(),
                    confirmedNoMutation ? "TRANSITION_BLOCKED" : "TRANSITION_REQUIRES_INSPECTION",
                    run.getReason());
        }
        releaseReservations(task, confirmedNoMutation);
        var incident = em.find(FailureIncident.class, run.getId());
        if (incident != null) {
            incident.transitionStopped(confirmedNoMutation, reason);
        }
    }

    private void applyRestoredResult(
            OperationTask task,
            OperationJob job,
            TransitionRun run,
            DatabaseCluster cluster,
            JsonNode result) {
        rebind(cluster, run, result);
        run.recordDataLossPossible(result.path("dataLossPossible").asBoolean());
        run.restored(result.toString());
        var incident = em.find(FailureIncident.class, run.getId());
        if (incident != null) {
            incident.transitionRestored();
        }
        releaseReservations(task, true);
        if (job.getStatus() == JobStatus.RUNNING)
            job.succeed(LocalDateTime.now(), "서비스 쓰기 재개 · 후속 보호 복원 대기");
    }

    /** 전환 시도와 서비스 복원·차단·점검 필요·진행 중 상태별 건수입니다. */
    public record Statistics(
            long attempts,
            long serviceRestored,
            long blocked,
            long requiresInspection,
            long inProgress) {}

    /** 저장된 전환 상태를 집계하며 상태나 실행권을 변경하지 않습니다. */
    @Transactional(readOnly = true)
    public Statistics statistics(String clusterId) {
        var counts = new HashMap<String, Long>();
        for (var row :
                em.createQuery(
                                "select r.state,count(r) from TransitionRun r where r.clusterId=:id"
                                        + " group by r.state",
                                Object[].class)
                        .setParameter("id", clusterId)
                        .getResultList()) {
            counts.put((String) row[0], (Long) row[1]);
        }
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return new Statistics(
                total,
                counts.getOrDefault("SERVICE_RESTORED", 0L),
                counts.getOrDefault("BLOCKED", 0L),
                counts.getOrDefault("REQUIRES_INSPECTION", 0L),
                counts.getOrDefault("REQUESTED", 0L) + counts.getOrDefault("EXECUTING", 0L));
    }

    /** 클러스터의 최근 전환 30개를 생성 시각 역순으로 조회합니다. */
    @Transactional(readOnly = true)
    public List<TransitionRun> history(String clusterId) {
        return em.createQuery(
                        "select r from TransitionRun r where r.clusterId=:id order by r.createdAt"
                                + " desc",
                        TransitionRun.class)
                .setParameter("id", clusterId)
                .setMaxResults(30)
                .getResultList();
    }

    private String block(TransitionRun run, String reason) {
        run.blocked(reason, null);
        var incident = em.find(FailureIncident.class, run.getId());
        if (incident != null && !run.isMutationStarted()) incident.transitionStopped(true, reason);
        return reason;
    }

    private boolean taskBindingMatches(
            OperationTask task, OperationJob job, TransitionRun run, DatabaseCluster cluster) {
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        if (run.getStrategy() == FailoverStrategy.BEST_EFFORT && !run.isMutationStarted()) {
            var expected =
                    json.valueToTree(
                            currentCandidates(cluster.getId(), run.getSourceUuid()).stream()
                                    .map(
                                            replica ->
                                                    Map.of(
                                                            "reference",
                                                            reference(
                                                                    replica.getHostId(),
                                                                    replica.getId(),
                                                                    replica.getRuntimeId(),
                                                                    replica.getJobId().toString()),
                                                            "serverUuid",
                                                            replica.getServerUuid()))
                                    .toList());
            if (!expected.equals(parse(task.getParametersJson()).path("candidates"))) return false;
        }
        return database != null
                && task.getTaskType() == OperationTaskType.MYSQL_TRANSITION
                && Objects.equals(job.getId(), run.getJobId())
                && Objects.equals(job.getTargetDatabaseId(), database.getId())
                && Objects.equals(database.getInstanceId(), run.getSourceInstanceId())
                && Objects.equals(task.getExpectedInstanceId(), database.getInstanceId())
                && Objects.equals(
                        task.getExpectedTopologyVersion(), TopologyService.targetVersion(database));
    }

    private boolean rebindTargetExists(TransitionRun run, DatabaseCluster cluster) {
        var target = em.find(DatabaseInstance.class, run.getTargetInstanceId());
        var source = em.find(InstanceDeployment.class, run.getSourceInstanceId());
        var candidate = em.find(ReplicaDeployment.class, run.getTargetInstanceId());
        return source != null
                && target != null
                && "FLEETOPS_MANAGED".equals(target.getOwnership())
                && Objects.equals(target.getHostId(), cluster.getHostId())
                && Objects.equals(target.getServerUuid(), run.getTargetUuid())
                && Objects.equals(source.getServerUuid(), run.getSourceUuid())
                && (run.getIntent() == TransitionGate.Intent.PITR_CUTOVER
                        || (candidate != null
                                && Objects.equals(candidate.getSourceUuid(), run.getSourceUuid())))
                && em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId()) != null;
    }

    private void rebind(DatabaseCluster cluster, TransitionRun run, JsonNode result) {
        var old = em.find(InstanceDeployment.class, run.getSourceInstanceId());
        var candidate = em.find(ReplicaDeployment.class, run.getTargetInstanceId());
        var database =
                em.find(
                        ManagedDatabase.class,
                        cluster.getPrimaryDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        boolean recovery = run.getIntent() == TransitionGate.Intent.PITR_CUTOVER;
        var target = em.find(DatabaseInstance.class, run.getTargetInstanceId());
        Long originJobId = recovery ? run.getJobId() : candidate.getJobId();
        String commandId = recovery ? target.getId() : candidate.getJobId().toString();
        var promoted =
                new InstanceDeployment(
                        target.getId(),
                        target.getHostId(),
                        old.getProfileId(),
                        old.getCredentialRef(),
                        database.getId(),
                        originJobId,
                        commandId);
        String runtimeId = result.path("targetRuntimeId").asText(target.getRuntimeRef());
        promoted.available(runtimeId, target.getServerUuid(), 0);
        em.persist(promoted);
        old.stopped();
        var oldReplica = em.find(ReplicaDeployment.class, old.getId());
        if (oldReplica != null) oldReplica.stopped();
        if (candidate != null) candidate.promoted();
        target.promote(runtimeId);
        database.changeConnection(
                "fleetops-db-" + target.getId(),
                3306,
                database.getDatabaseName(),
                database.getEngine());
        database.linkInstance(target.getId());
        cluster.promote(target.getId());
        if (recovery) pitr.switched(run);
        for (var reservation :
                em.createQuery(
                                "select r from OperationReservation r where r.targetId=:id and"
                                        + " r.retained=true",
                                OperationReservation.class)
                        .setParameter("id", old.getId())
                        .getResultList()) reservation.releaseCompute();
    }

    private void releaseReservations(OperationTask task, boolean safeToRelease) {
        for (String suffix : List.of("", "-target")) {
            var reservation = em.find(OperationReservation.class, "task-" + task.getId() + suffix);
            if (reservation != null) {
                if (safeToRelease) em.remove(reservation);
                else reservation.markUncertain();
            }
        }
    }

    private DatabaseCluster transitionCluster(TransitionRun run) {
        // 승인/전환 요청과 같은 RecoveryRun → Cluster 순서를 유지한다.
        if (run.getIntent() == TransitionGate.Intent.PITR_CUTOVER) {
            em.find(
                    com.dbfleetops.recovery.RecoveryRun.class,
                    run.getRecoveryRunId(),
                    LockModeType.PESSIMISTIC_WRITE);
        }
        return cluster(run.getClusterId());
    }

    private DatabaseCluster cluster(String id) {
        var cluster = em.find(DatabaseCluster.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (cluster == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return cluster;
    }

    private Map<String, Object> reference(
            String host, String instance, String runtime, String commandId) {
        return Map.of(
                "HostID",
                host,
                "InstanceID",
                instance,
                "RuntimeID",
                runtime,
                "VolumeID",
                instance,
                "CommandID",
                commandId);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("전환 명령 직렬화 실패", e);
        }
    }

    private JsonNode parse(String value) {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }
}
