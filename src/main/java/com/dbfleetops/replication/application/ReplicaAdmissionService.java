package com.dbfleetops.replication.application;

import static com.dbfleetops.replication.application.ClusterService.*;

import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.application.TopologyService;
import com.dbfleetops.topology.domain.*;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
@Transactional
public class ReplicaAdmissionService {
    private static final long GIB = 1024L * 1024 * 1024;
    private static final ResourceRequirements REPLICA_RESOURCES =
            new ResourceRequirements(1, GIB, 10 * GIB);
    private static final ResourceRequirements PROXY_RESOURCES =
            new ResourceRequirements(0.25, GIB / 8, GIB / 64);
    private static final Duration FRESHNESS = Duration.ofSeconds(15);
    private final EntityManager em;
    private final ClusterService clusters;
    private final ReplicaService replicas;

    public ReplicaAdmissionService(
            EntityManager em, ClusterService clusters, ReplicaService replicas) {
        this.em = em;
        this.clusters = clusters;
        this.replicas = replicas;
    }

    /** 자동 정책의 사전 확인이다. 실제 실행권 획득 시 admit에서 같은 예산을 다시 예약한다. */
    public String scaleOutBlockReason(String clusterId) {
        var cluster = clusters.require(clusterId);
        var host = em.find(ManagedHost.class, cluster.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        var reservations = reservations(host.getId());
        if (reservations.stream().anyMatch(OperationReservation::isUncertain)) {
            return "호스트의 미확정 작업을 먼저 확인해야 합니다.";
        }
        var requested =
                cluster.getProxyRuntimeId() == null
                        ? new ResourceRequirements(
                                REPLICA_RESOURCES.cpu() + PROXY_RESOURCES.cpu(),
                                REPLICA_RESOURCES.memoryBytes() + PROXY_RESOURCES.memoryBytes(),
                                REPLICA_RESOURCES.storageBytes() + PROXY_RESOURCES.storageBytes())
                        : REPLICA_RESOURCES;
        var active =
                reservations.stream()
                        .filter(
                                row ->
                                        !row.isRetained()
                                                && row.getTargetId()
                                                        .equals(cluster.getPrimaryInstanceId()))
                        .map(OperationReservation::getKind)
                        .toList();
        var decision =
                new OperationGuard()
                        .evaluate(
                                new OperationGuard.OperationIntent(
                                        OperationKind.SEED,
                                        host.getId(),
                                        cluster.getPrimaryInstanceId(),
                                        "preview",
                                        "read-scale-preview",
                                        requested),
                                new OperationGuard.ResourceSnapshot(
                                        true,
                                        host.getId(),
                                        "preview",
                                        true,
                                        active,
                                        new ResourceRequirements(
                                                host.getCpuBudget(),
                                                host.getMemoryBudgetBytes(),
                                                host.getStorageBudgetBytes()),
                                        reservedResources(reservations)));
        return decision.allowed() ? null : decision.reason();
    }

    public String admit(OperationTask task, OperationJob job) {
        var replica =
                em.find(
                        ReplicaDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            return "Replica 생성 기록이 없습니다.";
        }
        var cluster = clusters.require(replica.getClusterId());
        var database =
                em.find(
                        ManagedDatabase.class,
                        cluster.getPrimaryDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var host = em.find(ManagedHost.class, replica.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        boolean retiring = task.getTaskType() == OperationTaskType.MYSQL_REPLICA_RETIRE;
        if (retiring != (job.getJobType() == JobType.REPLICA_RETIRE))
            return "Replica Job과 Task 유형이 다릅니다.";
        if (!(retiring ? "DRAINING" : "CREATING").equals(replica.getState())
                || !Objects.equals(
                        job.getId(), retiring ? replica.getRetireJobId() : replica.getJobId())
                || !Objects.equals(task.getAgentId(), host.getAgentId())
                || !Objects.equals(database.getAssignedAgentId(), host.getAgentId())
                || !Objects.equals(cluster.getPrimaryInstanceId(), database.getInstanceId())
                || !Objects.equals(
                        task.getExpectedTopologyVersion(),
                        TopologyService.targetVersion(database))) {
            return "Replica 명령 대상 또는 호스트 연결이 변경되었습니다.";
        }
        var observation = em.find(InstanceObservation.class, database.getId());
        if (observation == null
                || !"UP".equals(observation.getStatus())
                || observation.getObservedAt().isBefore(Instant.now().minus(FRESHNESS))
                || !Objects.equals(
                        observation.getTargetVersion(), task.getExpectedTopologyVersion())
                || !Objects.equals(observation.getInstanceId(), cluster.getPrimaryInstanceId())
                || !Objects.equals(observation.getObserverHostId(), host.getId())) {
            return "Primary의 신선한 관측이 없습니다.";
        }
        if (retiring
                && replicas.rows(cluster.getId()).stream()
                                .filter(
                                        row ->
                                                !row.getId().equals(replica.getId())
                                                        && "READY".equals(row.getState())
                                                        && row.isEligibleAt(Instant.now()))
                                .count()
                        < cluster.getMinimumReplicas()) {
            return "배출 실행 전 다른 적격 사본 수가 최소치 아래로 내려갔습니다.";
        }
        var reservations = reservations(host.getId());
        var reserved = reservedResources(reservations);
        var active =
                reservations.stream()
                        .filter(
                                r ->
                                        r.getTargetId()
                                                        .equals(
                                                                retiring
                                                                        ? replica.getId()
                                                                        : cluster
                                                                                .getPrimaryInstanceId())
                                                && !r.isRetained())
                        .map(r -> r.isUncertain() ? OperationKind.UNKNOWN : r.getKind())
                        .toList();
        boolean needsProxy = !retiring && cluster.getProxyRuntimeId() == null;
        if (needsProxy && em.find(OperationReservation.class, "proxy-" + cluster.getId()) != null) {
            return "이전 Proxy 생성의 실제 종료 확인이 필요합니다.";
        }
        var requested =
                retiring
                        ? ResourceRequirements.NONE
                        : needsProxy
                                ? new ResourceRequirements(
                                        REPLICA_RESOURCES.cpu() + PROXY_RESOURCES.cpu(),
                                        REPLICA_RESOURCES.memoryBytes()
                                                + PROXY_RESOURCES.memoryBytes(),
                                        REPLICA_RESOURCES.storageBytes()
                                                + PROXY_RESOURCES.storageBytes())
                                : REPLICA_RESOURCES;
        var decision =
                new OperationGuard()
                        .evaluate(
                                new OperationGuard.OperationIntent(
                                        retiring ? OperationKind.RETIRE : OperationKind.SEED,
                                        host.getId(),
                                        retiring ? replica.getId() : cluster.getPrimaryInstanceId(),
                                        task.getExpectedTopologyVersion(),
                                        "task-" + task.getId(),
                                        requested),
                                new OperationGuard.ResourceSnapshot(
                                        true,
                                        host.getId(),
                                        TopologyService.targetVersion(database),
                                        true,
                                        active,
                                        new ResourceRequirements(
                                                host.getCpuBudget(),
                                                host.getMemoryBudgetBytes(),
                                                host.getStorageBudgetBytes()),
                                        reserved));
        if (!decision.allowed()) {
            return decision.reason();
        }
        reserve(task, replica, cluster, host, retiring, needsProxy);
        return null;
    }

    private List<OperationReservation> reservations(String hostId) {
        return em.createQuery(
                        "select r from OperationReservation r where r.hostId=:host",
                        OperationReservation.class)
                .setParameter("host", hostId)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
    }

    private ResourceRequirements reservedResources(List<OperationReservation> reservations) {
        return new ResourceRequirements(
                reservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                reservations.stream()
                        .mapToLong(OperationReservation::getMemoryBytes)
                        .reduce(0, Math::addExact),
                reservations.stream()
                        .mapToLong(OperationReservation::getStorageBytes)
                        .reduce(0, Math::addExact));
    }

    private void reserve(
            OperationTask task,
            ReplicaDeployment replica,
            DatabaseCluster cluster,
            ManagedHost host,
            boolean retiring,
            boolean needsProxy) {
        if (needsProxy) {
            em.persist(
                    new OperationReservation(
                            "proxy-" + cluster.getId(),
                            host.getId(),
                            cluster.getId(),
                            OperationKind.CONFIGURE,
                            PROXY_RESOURCES));
        }
        em.persist(
                new OperationReservation(
                        "task-" + task.getId(),
                        host.getId(),
                        replica.getId(),
                        retiring ? OperationKind.RETIRE : OperationKind.RESTORE,
                        retiring ? ResourceRequirements.NONE : REPLICA_RESOURCES));
        if (!retiring)
            em.persist(
                    new OperationReservation(
                            "task-" + task.getId() + "-source",
                            host.getId(),
                            cluster.getPrimaryInstanceId(),
                            OperationKind.SEED,
                            ResourceRequirements.NONE));
    }
}
