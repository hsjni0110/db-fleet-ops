package com.dbfleetops.ha.application;

import static org.springframework.http.HttpStatus.*;

import com.dbfleetops.ha.application.required.ReplicaLoadObservations;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.replication.application.ClusterService;
import com.dbfleetops.replication.application.ReplicaAdmissionService;
import com.dbfleetops.replication.application.ReplicaService;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
public class ReadScalingService {
    private final EntityManager em;
    private final ClusterService clusters;
    private final ReplicaService replicas;
    private final ReplicaLoadObservations loadReader;
    private final ObjectMapper json;
    private final Clock clock;
    private final ReplicaAdmissionService admission;
    private final HAObservationService observations;
    private final FailoverCoordinator failover;

    public ReadScalingService(
            EntityManager em,
            ClusterService clusters,
            ReplicaService replicas,
            ReplicaLoadObservations loadReader,
            ObjectMapper json,
            Clock clock,
            ReplicaAdmissionService admission,
            HAObservationService observations,
            FailoverCoordinator failover) {
        this.em = em;
        this.clusters = clusters;
        this.replicas = replicas;
        this.loadReader = loadReader;
        this.json = json;
        this.clock = clock;
        this.admission = admission;
        this.observations = observations;
        this.failover = failover;
    }

    public record Configure(
            boolean enabled,
            double scaleOutCpuPercent,
            double scaleInCpuPercent,
            double scaleOutDiskReadMiB,
            Integer outSeconds,
            Integer inSeconds,
            Integer cooldownSeconds) {}

    public record View(
            boolean enabled,
            long policyVersion,
            double scaleOutCpuPercent,
            double scaleInCpuPercent,
            double scaleOutDiskReadMiB,
            int outSeconds,
            int inSeconds,
            int cooldownSeconds,
            String reason,
            String expansionEffectReason,
            String lastScaleOutBlockedReason,
            java.time.Instant lastScaleOutBlockedAt,
            Long pendingJobId,
            boolean expansionPaused,
            int target,
            long ready,
            long allocated,
            ReadScalePolicy.Sample sample) {}

    public View configure(String id, Configure request) {
        clusters.require(id);
        var state = state(id);
        if (em.find(HAConfiguration.class, id) == null) em.persist(new HAConfiguration(id));
        try {
            state.configure(
                    request.enabled(),
                    request.scaleOutCpuPercent(),
                    request.scaleInCpuPercent(),
                    request.scaleOutDiskReadMiB(),
                    request.outSeconds() == null ? 60 : request.outSeconds(),
                    request.inSeconds() == null ? 600 : request.inSeconds(),
                    request.cooldownSeconds() == null ? 300 : request.cooldownSeconds());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, invalid.getMessage());
        }
        return view(id);
    }

    @Transactional(readOnly = true)
    public List<String> clusterIds() {
        return em.createQuery("select c.id from DatabaseCluster c", String.class).getResultList();
    }

    /** 화면 접속과 관계없이 Worker가 호출한다. 정책 행 잠금으로 중복 판단을 직렬화한다. */
    public void tick(String id) {
        var cluster = clusters.require(id);
        var state = state(id);
        if (reconcilePending(state)) return;
        if (!state.usesAgentResources()) {
            state.hold("Agent 관측 기반 정책을 설정하세요.");
            return;
        }
        var ids =
                replicas.list(id).stream()
                        .filter(ReplicaService.View::eligible)
                        .map(ReplicaService.View::instanceId)
                        .toList();
        var observation = loadReader.read(ids, clock.instant(), false);
        if (observation.blockedReason() != null) {
            state.hold(observation.blockedReason());
            return;
        }
        try {
            state.receive(
                    json.writeValueAsString(observation.sample()),
                    observation.sample().end(),
                    cluster.getTopologyVersion());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
        evaluate(cluster, state, observation.sample());
    }

    private void evaluate(
            DatabaseCluster cluster, ReadScalingState state, ReadScalePolicy.Sample sample) {
        if (!state.isEnabled()) {
            state.hold("자동 확장이 비활성 상태입니다.");
            return;
        }
        String blocked = safetyBlock(cluster);
        if (blocked != null) {
            state.hold(blocked);
            return;
        }
        var rows = replicas.list(cluster.getId());
        long ready = rows.stream().filter(ReplicaService.View::eligible).count();
        long allocated =
                rows.stream()
                        .filter(
                                row ->
                                        !Set.of("PRIMARY", "BLOCKED", "STOPPED")
                                                .contains(row.state()))
                        .count();
        if (allocated != ready || ready != cluster.getTargetReplicas()) {
            state.hold("목표 사본의 복제·라우팅 보호 조건 또는 생성·배출 완료를 기다립니다.");
            return;
        }
        state.checkEffect(sample);
        var decision =
                state.getPolicy()
                        .observe(
                                sample,
                                clock.instant(),
                                state.outCpu(),
                                state.inCpu(),
                                state.outReadMiB(),
                                Math.toIntExact(ready),
                                cluster.getMinimumReplicas(),
                                cluster.getMaximumReplicas());
        if (decision.action() == ReadScalePolicy.Action.HOLD) {
            state.decision(decision.reason());
            return;
        }
        if (decision.action() == ReadScalePolicy.Action.OUT) {
            if (sample.hostCpuPercent() >= 85
                    || sample.hostMemoryAvailableBytes() < 1536L * 1024 * 1024) {
                state.blockExpansion("호스트 자원 부족: CPU 85% 이상 또는 가용 메모리 1.5 GiB 미만", clock.instant());
                return;
            }

            if (state.isExpansionPaused() || state.needsEffectCheck()) {
                state.hold("증설 효과 미확인 또는 개선 없음 · 추가 증설 보류");
                return;
            }
            blocked = admission.scaleOutBlockReason(cluster.getId());
            if (blocked != null) {
                state.blockExpansion(blocked, clock.instant());
                return;
            }
            var created =
                    replicas.createForReadScaling(
                            cluster.getId(),
                            new ReplicaService.Create(
                                    UUID.randomUUID().toString(),
                                    cluster.getHostId(),
                                    cluster.getPrimaryInstanceId(),
                                    "INSTANCE_USER_DATA"));
            state.started(created.jobId(), created.instanceId(), decision.action(), sample);
        } else {
            var candidate =
                    rows.stream()
                            .filter(ReplicaService.View::eligible)
                            .sorted(java.util.Comparator.comparing(ReplicaService.View::instanceId))
                            .findFirst()
                            .orElseThrow();
            var retired =
                    replicas.retireForReadScaling(
                            cluster.getId(),
                            candidate.instanceId(),
                            new ReplicaService.Retire(UUID.randomUUID().toString(), 10));
            state.started(retired.retireJobId(), retired.instanceId(), decision.action(), sample);
        }
    }

    private boolean reconcilePending(ReadScalingState state) {
        if (state.getPendingJobId() == null) return false;
        var job = em.find(OperationJob.class, state.getPendingJobId());
        if (job != null && Set.of(JobStatus.QUEUED, JobStatus.RUNNING).contains(job.getStatus())) {
            state.hold("Replica 변경 작업 진행 중 · 추가 변경 보류");
            return true;
        }
        if (job != null && job.getStatus() == JobStatus.SUCCEEDED) {
            if ("OUT".equals(state.getPendingAction())
                    && !replicas.list(state.getClusterId()).stream()
                            .anyMatch(
                                    row ->
                                            row.instanceId().equals(state.getPendingInstanceId())
                                                    && row.eligible())) {
                state.hold("생성 Job 완료 · 실제 읽기 적격성 확인 대기");
                return true;
            }
            state.finished(true, clock.instant());
        } else {
            state.finished(false, clock.instant());
        }
        return true;
    }

    private String safetyBlock(DatabaseCluster cluster) {
        var assessment =
                observations
                        .snapshot(cluster.getId(), failover.policy(cluster.getId()))
                        .assessment();
        if (assessment.state() != FailureAssessment.State.HEALTHY) {
            return "HA 확인 대기: " + assessment.reason();
        }
        if (transitions(cluster).stream()
                .anyMatch(
                        run ->
                                Set.of("REQUESTED", "EXECUTING", "REQUIRES_INSPECTION")
                                        .contains(run.getState()))) {
            return "진행 중이거나 결과가 미확정인 전환 작업을 먼저 완료해야 합니다.";
        }
        long activeJobs =
                em.createQuery(
                                "select count(j) from OperationJob j where j.targetDatabaseId=:id"
                                        + " and j.status in :states and j.jobType <> :workload",
                                Long.class)
                        .setParameter("id", cluster.getPrimaryDatabaseId())
                        .setParameter("states", List.of(JobStatus.QUEUED, JobStatus.RUNNING))
                        .setParameter(
                                "workload", com.dbfleetops.operation.job.domain.JobType.WORKLOAD)
                        .getSingleResult();
        if (activeJobs > 0) return "기존 백업·복구·관리 작업 완료를 기다립니다.";
        long uncertain =
                em.createQuery(
                                "select count(r) from OperationReservation r where r.hostId=:id and"
                                        + " r.uncertain=true",
                                Long.class)
                        .setParameter("id", cluster.getHostId())
                        .getSingleResult();
        return uncertain > 0 ? "호스트의 미확정 작업을 먼저 확인해야 합니다." : null;
    }

    private List<TransitionRun> transitions(DatabaseCluster cluster) {
        return em.createQuery(
                        "select r from TransitionRun r where r.clusterId=:id", TransitionRun.class)
                .setParameter("id", cluster.getId())
                .getResultList();
    }

    private ReadScalingState state(String id) {
        var state =
                em.find(
                        ReadScalingState.class,
                        id,
                        jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (state == null) {
            state = new ReadScalingState(id);
            em.persist(state);
        }
        return state;
    }

    private ReadScalePolicy.Sample sample(ReadScalingState state) {
        if (!state.usesAgentResources() || state.getSampleJson() == null) return null;
        try {
            return json.readValue(state.getSampleJson(), ReadScalePolicy.Sample.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("계측 저장 형식 확인 필요", invalid);
        }
    }

    public View view(String id) {
        var cluster = clusters.require(id);
        var state = state(id);
        var rows = replicas.list(id);
        return new View(
                state.isEnabled() && state.usesAgentResources(),
                state.getPolicyVersion(),
                state.outCpu(),
                state.inCpu(),
                state.outReadMiB(),
                state.getOutSeconds(),
                state.getInSeconds(),
                state.getCooldownSeconds(),
                state.getReason(),
                state.getExpansionEffectReason(),
                state.getLastScaleOutBlockedReason(),
                state.getLastScaleOutBlockedAt(),
                state.getPendingJobId(),
                state.isExpansionPaused(),
                cluster.getTargetReplicas(),
                rows.stream().filter(ReplicaService.View::eligible).count(),
                rows.stream()
                        .filter(
                                row ->
                                        !java.util.Set.of("PRIMARY", "BLOCKED", "STOPPED")
                                                .contains(row.state()))
                        .count(),
                sample(state));
    }
}
