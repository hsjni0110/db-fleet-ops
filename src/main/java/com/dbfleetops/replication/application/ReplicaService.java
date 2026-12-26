package com.dbfleetops.replication.application;

import static com.dbfleetops.replication.application.ClusterService.*;

import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
@Transactional
public class ReplicaService {
    private static final Set<String> ACTIVE_STATES = Set.of("CREATING", "DRAINING");
    private final EntityManager em;
    private final ClusterService clusters;
    private final ObjectMapper json;

    public ReplicaService(EntityManager em, ClusterService clusters, ObjectMapper json) {
        this.em = em;
        this.clusters = clusters;
        this.json = json;
    }

    public record Create(
            String requestId, String targetHostId, String sourceInstanceId, String seedScope) {}

    public record View(
            String instanceId,
            String clusterId,
            String hostId,
            Long jobId,
            Long retireJobId,
            String state,
            String serverUuid,
            long serverId,
            String volumeId,
            String runtimeId,
            Integer publishedPort,
            String reason,
            boolean eligible,
            Instant observedAt,
            String routingState,
            JsonNode evidence,
            JsonNode observation,
            String sourceInstanceId,
            boolean observationFresh,
            Instant sampledAt,
            Instant validUntil) {}

    public View create(String clusterId, Create request) {
        return create(clusterId, request, true, "operator");
    }

    public View createForReadScaling(String clusterId, Create request) {
        return create(clusterId, request, true, "read-autoscaling");
    }

    public View retireForReadScaling(String clusterId, String instanceId, Retire request) {
        return retire(clusterId, instanceId, request, "read-autoscaling");
    }

    public View replaceMissing(String clusterId, Create request) {
        return create(clusterId, request, false, "operator");
    }

    private View create(
            String clusterId, Create request, boolean adjustTarget, String requestedBy) {
        requireUuid(request.requestId());
        var cluster = clusters.require(clusterId);
        if (!cluster.getHostId().equals(request.targetHostId())) {
            throw conflict("현재 프로필은 동일 Docker 호스트의 전용 네트워크에서 생성합니다.");
        }
        if (!"INSTANCE_USER_DATA".equals(request.seedScope())
                || !cluster.getPrimaryInstanceId().equals(request.sourceInstanceId())) {
            throw bad("현재 Primary의 전체 업무 스키마 seed만 사용할 수 있습니다.");
        }
        var existing = em.find(ReplicaDeployment.class, request.requestId());
        if (existing != null) {
            if (!existing.getClusterId().equals(clusterId)
                    || !existing.getHostId().equals(request.targetHostId())) {
                throw conflict("같은 요청 ID에 다른 Replica 대상을 사용할 수 없습니다.");
            }
            return view(existing);
        }
        var replicas = rows(clusterId);
        if (replicas.stream().anyMatch(r -> ACTIVE_STATES.contains(r.getState()))) {
            throw conflict("이 클러스터의 생성·배출 작업이 끝난 뒤 요청하세요.");
        }
        long allocated =
                replicas.stream()
                        .filter(
                                r ->
                                        !Set.of("STOPPED", "BLOCKED", "PRIMARY")
                                                .contains(r.getState()))
                        .count();
        if (allocated >= cluster.getMaximumReplicas()) {
            throw conflict("Replica 예약 상한에 도달했습니다.");
        }
        var source = primary(cluster);
        if (!adjustTarget
                && replicas.stream()
                                .filter(row -> source.getServerUuid().equals(row.getSourceUuid()))
                                .filter(
                                        row ->
                                                !Set.of("STOPPED", "BLOCKED", "PRIMARY")
                                                        .contains(row.getState()))
                                .count()
                        >= cluster.getTargetReplicas()) {
            throw conflict("현재 Primary의 사본 예약이 이미 목표 수에 도달했습니다.");
        }
        var job =
                OperationJob.create(
                        JobType.REPLICA_CREATE,
                        cluster.getPrimaryDatabaseId(),
                        requestedBy,
                        request.requestId(),
                        request.requestId(),
                        LocalDateTime.now());
        em.persist(job);
        em.flush();
        var replica =
                new ReplicaDeployment(
                        request.requestId(),
                        clusterId,
                        request.targetHostId(),
                        source.getServerUuid(),
                        job.getId());
        if (replicas.stream().anyMatch(r -> r.getServerId() == replica.getServerId())) {
            throw conflict("server-id 충돌: 새로운 요청 ID가 필요합니다.");
        }
        em.persist(replica);
        var volume =
                new ManagedVolume(
                        replica.getId(),
                        replica.getHostId(),
                        replica.getId(),
                        "fleetops-volume-" + replica.getId());
        volume.requireInspection();
        em.persist(volume);
        if (adjustTarget) {
            cluster.reserveReplica(Math.toIntExact(allocated + 1));
        } else {
            cluster.changed();
        }
        return view(replica);
    }

    @Transactional(readOnly = true)
    public boolean readyForReadCheck(String instanceId) {
        var replica = em.find(ReplicaDeployment.class, instanceId);
        return replica != null
                && followsCurrentPrimary(replica)
                && replica.passesReadinessCheck(Instant.now());
    }

    private boolean followsCurrentPrimary(ReplicaDeployment replica) {
        var cluster = em.find(DatabaseCluster.class, replica.getClusterId());
        if (cluster == null) {
            return false;
        }
        var source = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        return source != null && source.getServerUuid().equals(replica.getSourceUuid());
    }

    public record Retire(String requestId, int drainTimeoutSeconds) {}

    public View retire(String clusterId, String instanceId, Retire request) {
        return retire(clusterId, instanceId, request, "operator");
    }

    private View retire(String clusterId, String instanceId, Retire request, String requestedBy) {
        requireUuid(request.requestId());
        if (request.drainTimeoutSeconds() < 1 || request.drainTimeoutSeconds() > 30) {
            throw bad("연결 배출 제한은 1~30초여야 합니다.");
        }
        var cluster = clusters.require(clusterId);
        var replica = em.find(ReplicaDeployment.class, instanceId, LockModeType.PESSIMISTIC_WRITE);
        if (replica == null || !clusterId.equals(replica.getClusterId()))
            throw conflict("이 클러스터의 Replica가 아닙니다.");
        if (request.requestId().equals(replica.getRetireRequestId())) {
            if (request.drainTimeoutSeconds() != replica.getDrainTimeoutSeconds())
                throw conflict("같은 요청 ID의 배출 정책을 바꿀 수 없습니다.");
            return view(replica);
        }
        var all = rows(clusterId);
        if (all.stream().anyMatch(row -> ACTIVE_STATES.contains(row.getState())))
            throw conflict("클러스터의 변경 작업이 진행 중입니다.");
        long ready = all.stream().filter(row -> view(row).eligible()).count();
        if (!"READY".equals(replica.getState())
                || !view(replica).eligible()
                || ready <= cluster.getMinimumReplicas()) {
            throw conflict("신선한 적격 사본과 최소 Replica 수를 유지해야 합니다.");
        }
        var job =
                OperationJob.create(
                        JobType.REPLICA_RETIRE,
                        cluster.getPrimaryDatabaseId(),
                        requestedBy,
                        request.requestId(),
                        instanceId,
                        LocalDateTime.now());
        em.persist(job);
        em.flush();
        replica.drain(job.getId(), request.requestId(), request.drainTimeoutSeconds());
        cluster.changed();
        return view(replica);
    }

    public List<View> list(String clusterId) {
        clusters.require(clusterId);
        return rows(clusterId).stream().map(this::view).toList();
    }

    List<ReplicaDeployment> rows(String clusterId) {
        return em.createQuery(
                        "select r from ReplicaDeployment r where r.clusterId=:cluster",
                        ReplicaDeployment.class)
                .setParameter("cluster", clusterId)
                .getResultList();
    }

    InstanceDeployment primary(DatabaseCluster cluster) {
        var source =
                em.find(
                        InstanceDeployment.class,
                        cluster.getPrimaryInstanceId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (source == null || !"AVAILABLE".equals(source.getState())) {
            throw conflict("검증된 Primary가 없습니다.");
        }
        return source;
    }

    private View view(ReplicaDeployment replica) {
        var job = em.find(OperationJob.class, replica.getJobId());
        String state = replica.getState();
        String reason = replica.getReason();
        if ("CREATING".equals(state) && job != null && job.getStatus() == JobStatus.FAILED) {
            state = "OPERATION_BLOCKED".equals(job.getResultCode()) ? "BLOCKED" : "QUARANTINED";
            reason = job.getResultMessage();
        }
        var sources =
                em.createQuery(
                                "select i.id from DatabaseInstance i where i.serverUuid=:uuid",
                                String.class)
                        .setParameter("uuid", replica.getSourceUuid())
                        .getResultList();
        var sampledAt = Instant.now();
        return new View(
                replica.getId(),
                replica.getClusterId(),
                replica.getHostId(),
                replica.getJobId(),
                replica.getRetireJobId(),
                state,
                replica.getServerUuid(),
                replica.getServerId(),
                replica.getId(),
                replica.getRuntimeId(),
                replica.getPublishedPort(),
                reason,
                followsCurrentPrimary(replica) && replica.isEligibleAt(sampledAt),
                replica.getObservedAt(),
                replica.routingState(sampledAt),
                parse(replica.getEvidenceJson()),
                parse(replica.getObservationJson()),
                sources.size() == 1 ? sources.getFirst() : null,
                replica.isObservationFreshAt(sampledAt),
                sampledAt,
                replica.eligibilityValidUntil());
    }

    private JsonNode parse(String value) {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (Exception invalid) {
            return json.createObjectNode();
        }
    }
}
