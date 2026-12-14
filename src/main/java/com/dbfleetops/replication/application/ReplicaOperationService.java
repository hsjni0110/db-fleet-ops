package com.dbfleetops.replication.application;

import static com.dbfleetops.replication.application.ClusterService.*;

import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.application.TopologyService;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
@Transactional
public class ReplicaOperationService {
    private final EntityManager em;
    private final ClusterService clusters;
    private final ReplicaService replicas;
    private final ObjectMapper json;
    private final ReplicaAdmissionService admission;

    public ReplicaOperationService(
            EntityManager em,
            ClusterService clusters,
            ReplicaService replicas,
            ObjectMapper json,
            ReplicaAdmissionService admission) {
        this.em = em;
        this.clusters = clusters;
        this.replicas = replicas;
        this.json = json;
        this.admission = admission;
    }

    public void start(OperationJob job) {
        var replica =
                em.find(
                        ReplicaDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            throw conflict("Replica 작업 대상이 없습니다.");
        }
        var cluster = clusters.require(replica.getClusterId());
        var source = replicas.primary(cluster);
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        if (!em.createQuery(
                        "select t from OperationTask t where t.operationJobId=:job",
                        OperationTask.class)
                .setParameter("job", job.getId())
                .getResultList()
                .isEmpty()) return;
        var host = em.find(ManagedHost.class, replica.getHostId());
        var credential =
                em.createQuery(
                                "select c from DatabaseCredential c where c.databaseId=:db",
                                DatabaseCredential.class)
                        .setParameter("db", database.getId())
                        .getSingleResult();
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("instanceId", replica.getId());
        parameters.put("volumeId", replica.getId());
        parameters.put("hostId", replica.getHostId());
        parameters.put("clusterId", cluster.getId());
        parameters.put("topologyVersion", cluster.getTopologyVersion());
        parameters.put("proxyRuntimeId", cluster.getProxyRuntimeId());
        parameters.put("commandId", replica.getJobId().toString());
        parameters.put("serverId", replica.getServerId());
        parameters.put("sourceUuid", replica.getSourceUuid());
        parameters.put(
                "source",
                Map.of(
                        "HostID",
                        source.getHostId(),
                        "InstanceID",
                        source.getId(),
                        "RuntimeID",
                        source.getRuntimeId(),
                        "VolumeID",
                        source.getId(),
                        "CommandID",
                        source.getJobId().toString()));
        boolean retiring = job.getJobType() == JobType.REPLICA_RETIRE;
        if (retiring) {
            parameters.put("runtimeId", replica.getRuntimeId());
            parameters.put("expectedServerUuid", replica.getServerUuid());
            parameters.put("drainTimeoutSeconds", replica.getDrainTimeoutSeconds());
        }
        var task =
                OperationTask.createForJob(
                        host.getAgentId(),
                        job.getId(),
                        credential.getId(),
                        retiring
                                ? OperationTaskType.MYSQL_REPLICA_RETIRE
                                : OperationTaskType.MYSQL_REPLICA_CREATE,
                        encode(parameters));
        task.captureTarget(TopologyService.targetVersion(database), database.getInstanceId());
        em.persist(task);
    }

    public String admit(OperationTask task, OperationJob job) {
        String reason = admission.admit(task, job);
        if (reason != null) finishUnstarted(job, List.of(task), reason);
        return reason;
    }

    public void cancelBeforeExecution(OperationJob job, List<OperationTask> tasks) {
        finishUnstarted(job, tasks, "실행 전 취소");
    }

    private void finishUnstarted(OperationJob job, List<OperationTask> tasks, String reason) {
        if ((job.getJobType() != JobType.REPLICA_CREATE
                        && job.getJobType() != JobType.REPLICA_RETIRE)
                || tasks.stream().anyMatch(task -> task.getExecutionAttempt() != 0)) return;
        for (var task : tasks) {
            if (em.find(OperationReservation.class, "task-" + task.getId()) != null) {
                return;
            }
        }
        var replica =
                em.find(
                        ReplicaDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            return;
        }
        if (job.getJobType() == JobType.REPLICA_CREATE
                && Objects.equals(job.getId(), replica.getJobId())
                && "CREATING".equals(replica.getState())
                && replica.getRuntimeId() == null) {
            replica.blocked(reason);
        } else if (job.getJobType() == JobType.REPLICA_RETIRE
                && Objects.equals(job.getId(), replica.getRetireJobId())
                && "DRAINING".equals(replica.getState())) {
            replica.cancelDrain();
            clusters.require(replica.getClusterId()).changed();
        }
    }

    public void result(OperationTask task, boolean verified) {
        var job =
                em.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var replica =
                em.find(
                        ReplicaDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            return;
        }
        var cluster = clusters.require(replica.getClusterId());
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        var result = parse(task.getResultPayloadJson());
        boolean targetUnchanged =
                Objects.equals(database.getInstanceId(), cluster.getPrimaryInstanceId())
                        && Objects.equals(
                                TopologyService.targetVersion(database),
                                task.getExpectedTopologyVersion());
        if (task.getTaskType() == OperationTaskType.MYSQL_REPLICA_RETIRE) {
            retirementResult(task, job, replica, cluster, result, verified && targetUnchanged);
            return;
        }
        if (!verified
                || job.getStatus() != JobStatus.RUNNING
                || !targetUnchanged
                || task.isCancellationRequested()
                || job.isCancellationRequested()
                || !result.path("verified").asBoolean()
                || !replica.getId().equals(result.path("instanceId").asText())
                || !replica.getHostId().equals(result.path("hostId").asText())
                || !replica.getSourceUuid()
                        .equals(result.path("manifest").path("sourceUuid").asText())
                || !"INSTANCE_USER_DATA".equals(result.path("manifest").path("scope").asText())) {
            quarantine(task, job, replica, result);
            return;
        }
        String uuid = result.path("serverUuid").asText();
        String runtime = result.path("runtimeId").asText();
        int port = result.path("publishedPort").asInt();
        if (runtime.isBlank()
                || uuid.isBlank()
                || uuid.equals(replica.getSourceUuid())
                || port != 0) {
            quarantine(task, job, replica, result);
            return;
        }
        var proxy = result.path("proxy");
        if (proxy.path("runtimeId").asText().isBlank()
                || proxy.path("writePort").asInt() < 1
                || proxy.path("readPort").asInt() < 1) {
            quarantine(task, job, replica, result);
            return;
        }
        cluster.routingReady(
                proxy.path("runtimeId").asText(),
                proxy.path("writePort").asInt(),
                proxy.path("readPort").asInt());
        var proxyReservation = em.find(OperationReservation.class, "proxy-" + cluster.getId());
        if (proxyReservation != null) proxyReservation.retain();
        replica.seeded(runtime, uuid, port, result.toString());
        em.persist(DatabaseInstance.managed(replica.getId(), replica.getHostId(), runtime, uuid));
        em.merge(
                new ManagedVolume(
                        replica.getId(),
                        replica.getHostId(),
                        replica.getId(),
                        "fleetops-volume-" + replica.getId()));
        var reservation = em.find(OperationReservation.class, "task-" + task.getId());
        if (reservation != null) reservation.retain();
        var sourceReservation =
                em.find(OperationReservation.class, "task-" + task.getId() + "-source");
        if (sourceReservation != null) em.remove(sourceReservation);
        if (job.getStatus() == JobStatus.RUNNING)
            job.succeed(LocalDateTime.now(), "전체 seed와 복제 시작 검증 완료 · 읽기 적격성 관측 대기");
    }

    private void retirementResult(
            OperationTask task,
            OperationJob job,
            ReplicaDeployment replica,
            DatabaseCluster cluster,
            JsonNode result,
            boolean verified) {
        if (!verified
                || job.getStatus() != JobStatus.RUNNING
                || job.isCancellationRequested()
                || task.isCancellationRequested()
                || !result.path("verified").asBoolean()
                || !replica.getId().equals(result.path("instanceId").asText())
                || !replica.getHostId().equals(result.path("hostId").asText())) {
            quarantine(task, job, replica, result);
            return;
        }
        var reservation = em.find(OperationReservation.class, "task-" + task.getId());
        if (result.path("drainTimedOut").asBoolean() && !result.path("removed").asBoolean()) {
            replica.cancelDrain();
            cluster.changed();
            if (reservation != null) em.remove(reservation);
            job.fail(LocalDateTime.now(), "READ_DRAIN_TIMEOUT", "기존 읽기 연결이 남아 축소 취소 · 목표 수 유지");
            return;
        }
        if (!result.path("removed").asBoolean()) {
            quarantine(task, job, replica, result);
            return;
        }
        replica.stopped();
        cluster.removedReplica();
        if (reservation != null) em.remove(reservation);
        for (var retained :
                em.createQuery(
                                "select r from OperationReservation r where r.targetId=:id and"
                                        + " r.retained=true",
                                OperationReservation.class)
                        .setParameter("id", replica.getId())
                        .getResultList()) {
            retained.releaseCompute();
        }
        job.succeed(LocalDateTime.now(), "읽기 연결 배출 후 컨테이너 제거 · 볼륨 보존");
    }

    private void quarantine(
            OperationTask task, OperationJob job, ReplicaDeployment replica, JsonNode result) {
        replica.quarantine(
                result.path("runtimeId").asText(),
                "seed 또는 실행 종료 검증 미완료 · 읽기 편입 차단",
                result.toString());
        var proxyReservation =
                em.find(OperationReservation.class, "proxy-" + replica.getClusterId());
        if (proxyReservation != null && !proxyReservation.isRetained())
            proxyReservation.markUncertain();
        for (String suffix : List.of("", "-source")) {
            var reservation = em.find(OperationReservation.class, "task-" + task.getId() + suffix);
            if (reservation != null) reservation.markUncertain();
        }
        if (job.getStatus() == JobStatus.RUNNING && !job.isCancellationRequested()) {
            job.fail(LocalDateTime.now(), "REPLICA_REQUIRES_INSPECTION", replica.getReason());
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalStateException("Replica 명령 직렬화 실패", invalid);
        }
    }

    private JsonNode parse(String value) {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (Exception invalid) {
            return json.createObjectNode();
        }
    }
}
