package com.dbfleetops.ha.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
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

    public record SwitchoverRequest(
            String requestId, String targetInstanceId, long topologyVersion) {}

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

    public String start(OperationJob job) {
        var run = em.find(TransitionRun.class, job.getRequestPayload());
        if (run == null) {
            String rejection = initializeAutomaticTransition(job);
            if (rejection != null) {
                return rejection;
            }
            run = em.find(TransitionRun.class, job.getRequestPayload());
        }
        if (run.getTargetInstanceId() == null) {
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
        var source = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        var candidates =
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:id and"
                                        + " r.state in ('READY','CATCHING_UP') order by r.id",
                                ReplicaDeployment.class)
                        .setParameter("id", cluster.getId())
                        .getResultList();
        if (source == null || candidates.isEmpty()) {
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
            blocked.blocked("검증할 원본 신원 또는 전체 seed 후보가 없습니다.", null);
            em.persist(blocked);
            return blocked.getReason();
        }
        var candidate = candidates.getFirst();
        var run =
                new TransitionRun(
                        incident.getId(),
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.HA_FAILOVER,
                        source.getId(),
                        source.getServerUuid(),
                        candidate.getId(),
                        candidate.getServerUuid(),
                        incident.getTopologyVersion(),
                        incident.getJobPolicyVersion());
        em.persist(run);
        return null;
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
        var readCredential = em.find(ProvisioningCredential.class, cluster.getReadCredentialRef());
        if (readCredential == null) {
            throw new IllegalStateException("등록된 읽기 계정 참조가 없습니다.");
        }
        parameters.put("readUsername", readCredential.getUsername());
        return parameters;
    }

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
                        .map(r -> r.isUncertain() ? OperationGuard.Kind.UNKNOWN : r.getKind())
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
                        OperationGuard.Kind.TRANSITION,
                        OperationGuard.Resources.NONE));
        em.persist(
                new OperationReservation(
                        "task-" + task.getId() + "-target",
                        host.getId(),
                        run.getTargetInstanceId(),
                        OperationGuard.Kind.TRANSITION,
                        OperationGuard.Resources.NONE));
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

    public void result(OperationTask task, boolean verified) {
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
        boolean matching =
                run.getId().equals(result.path("transitionId").asText())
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
        if (!verified
                || !matching
                || !result.path("verified").asBoolean()
                || !result.path("serviceRestored").asBoolean()
                || rejection != null
                || !rebindTargetExists(run, cluster)
                || !taskBindingMatches(task, job, run, cluster)
                || cluster.getTopologyVersion() != run.getTopologyVersion()
                || !cluster.getPrimaryInstanceId().equals(run.getSourceInstanceId())) {
            boolean confirmedNoMutation =
                    verified
                            && matching
                            && result.path("verified").asBoolean()
                            && !run.isMutationStarted()
                            && !result.path("mutationStarted").asBoolean();
            String reason = result.path("reason").asText("전환 종료 또는 실제 서비스 검증 미확인");
            if (confirmedNoMutation) {
                run.blocked(reason, result.toString());
            } else {
                run.requireInspection(reason, result.toString());
            }
            if (job.getStatus() == JobStatus.RUNNING) {
                job.fail(
                        LocalDateTime.now(),
                        confirmedNoMutation
                                ? "TRANSITION_BLOCKED"
                                : "TRANSITION_REQUIRES_INSPECTION",
                        run.getReason());
            }
            releaseReservations(task, confirmedNoMutation);
            var incident = em.find(FailureIncident.class, run.getId());
            if (incident != null) {
                incident.transitionStopped(confirmedNoMutation, reason);
            }
            return;
        }
        rebind(cluster, run, result);
        run.restored(result.toString());
        var incident = em.find(FailureIncident.class, run.getId());
        if (incident != null) {
            incident.transitionRestored();
        }
        releaseReservations(task, true);
        if (job.getStatus() == JobStatus.RUNNING)
            job.succeed(LocalDateTime.now(), "서비스 쓰기 재개 · 후속 보호 복원 대기");
    }

    public record Statistics(
            long attempts,
            long serviceRestored,
            long blocked,
            long requiresInspection,
            long inProgress) {}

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
        return reason;
    }

    private boolean taskBindingMatches(
            OperationTask task, OperationJob job, TransitionRun run, DatabaseCluster cluster) {
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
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

    private void releaseReservations(OperationTask task, boolean verified) {
        for (String suffix : List.of("", "-target")) {
            var reservation = em.find(OperationReservation.class, "task-" + task.getId() + suffix);
            if (reservation != null) {
                if (verified) em.remove(reservation);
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
