package com.dbfleetops.ha.application;

import static org.springframework.http.HttpStatus.*;

import com.dbfleetops.database.application.CredentialCipher;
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
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
public class ReadScalingService {
    private final EntityManager em;
    private final ClusterService clusters;
    private final ReplicaService replicas;
    private final CredentialCipher cipher;
    private final ObjectMapper json;
    private final Clock clock;
    private final ReplicaAdmissionService admission;
    private final HAObservationService observations;
    private final FailoverCoordinator failover;

    public ReadScalingService(
            EntityManager em,
            ClusterService clusters,
            ReplicaService replicas,
            CredentialCipher cipher,
            ObjectMapper json,
            Clock clock,
            ReplicaAdmissionService admission,
            HAObservationService observations,
            FailoverCoordinator failover) {
        this.em = em;
        this.clusters = clusters;
        this.replicas = replicas;
        this.cipher = cipher;
        this.json = json;
        this.clock = clock;
        this.admission = admission;
        this.observations = observations;
        this.failover = failover;
    }

    public record Configure(
            boolean enabled,
            String reporterId,
            String reporterToken,
            double capacityPerReplica,
            double targetP95Millis,
            Integer outSeconds,
            Integer inSeconds,
            Integer cooldownSeconds) {
        @Override
        public String toString() {
            return "읽기 확장 정책 설정";
        }
    }

    public record Report(
            String reporterId,
            long policyVersion,
            long topologyVersion,
            ReadScalePolicy.Sample sample) {}

    public record View(
            boolean enabled,
            long policyVersion,
            String reporterId,
            double capacityPerReplica,
            double targetP95Millis,
            int outSeconds,
            int inSeconds,
            int cooldownSeconds,
            String reason,
            Long pendingJobId,
            boolean expansionPaused,
            int target,
            long ready,
            long allocated,
            ReadScalePolicy.Sample sample) {}

    public View configure(String id, Configure request) {
        clusters.require(id);
        if (request.reporterId() == null
                || !request.reporterId().matches("[A-Za-z0-9_.-]{1,64}")
                || !Double.isFinite(request.capacityPerReplica())
                || request.capacityPerReplica() <= 0
                || !Double.isFinite(request.targetP95Millis())
                || request.targetP95Millis() <= 0) {
            throw new ResponseStatusException(BAD_REQUEST, "보고자 ID, 측정한 노드당 처리량과 목표 p95가 필요합니다.");
        }
        var state = state(id);
        if (em.find(HAConfiguration.class, id) == null) em.persist(new HAConfiguration(id));
        String token = state.getEncryptedToken();
        if (request.reporterToken() != null && !request.reporterToken().isBlank()) {
            if (request.reporterToken().length() < 32 || request.reporterToken().length() > 256) {
                throw new ResponseStatusException(BAD_REQUEST, "보고 토큰은 32~256자여야 합니다.");
            }
            token = cipher.encrypt(request.reporterToken());
        }
        if (token == null) throw new ResponseStatusException(BAD_REQUEST, "보고 토큰이 필요합니다.");
        try {
            state.configure(
                    request.enabled(),
                    request.reporterId(),
                    token,
                    request.capacityPerReplica(),
                    request.targetP95Millis(),
                    request.outSeconds() == null ? 60 : request.outSeconds(),
                    request.inSeconds() == null ? 600 : request.inSeconds(),
                    request.cooldownSeconds() == null ? 300 : request.cooldownSeconds());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, invalid.getMessage());
        }
        return view(id);
    }

    public void report(String id, String token, Report report) {
        var cluster = clusters.require(id);
        var state = state(id);
        if (token == null
                || state.getEncryptedToken() == null
                || !java.security.MessageDigest.isEqual(
                        token.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        cipher.decrypt(state.getEncryptedToken())
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(UNAUTHORIZED, "읽기 계측 인증 실패");
        }
        if (!java.util.Objects.equals(report.reporterId(), state.getReporterId())
                || report.policyVersion() != state.getPolicyVersion()
                || report.topologyVersion() != cluster.getTopologyVersion()) {
            throw new ResponseStatusException(CONFLICT, "보고자·정책·토폴로지가 변경되었습니다.");
        }
        try {
            if (report.sample() == null) throw new IllegalArgumentException("계측 구간이 필요합니다.");
            report.sample().validate();
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, invalid.getMessage());
        }
        Instant end = report.sample().end();
        if (end.isAfter(clock.instant())
                || end.isBefore(clock.instant().minus(ReadScalePolicy.FRESHNESS))
                || (state.getMetricEnd() != null
                        && (report.sample().start().isBefore(state.getMetricEnd())
                                || !end.isAfter(state.getMetricEnd())))) {
            throw new ResponseStatusException(CONFLICT, "계측이 오래되었거나 중복·겹침·미래 구간입니다.");
        }
        try {
            state.receive(json.writeValueAsString(report.sample()), end, report.topologyVersion());
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("계측 저장 실패", failure);
        }
        evaluate(cluster, state, report.sample());
    }

    private void evaluate(
            DatabaseCluster cluster, ReadScalingState state, ReadScalePolicy.Sample sample) {
        if (reconcilePending(state)) return;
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
                                state.getCapacityPerReplica(),
                                state.getTargetP95Millis(),
                                Math.toIntExact(ready),
                                cluster.getMinimumReplicas(),
                                cluster.getMaximumReplicas());
        if (decision.action() == ReadScalePolicy.Action.HOLD) {
            if (!state.isExpansionPaused() && !state.needsEffectCheck())
                state.decision(decision.reason());
            return;
        }
        if (decision.action() == ReadScalePolicy.Action.OUT) {
            if (state.isExpansionPaused() || state.needsEffectCheck()) {
                state.hold("증설 효과 미확인 또는 개선 없음 · 추가 증설 보류");
                return;
            }
            blocked = admission.scaleOutBlockReason(cluster.getId());
            if (blocked != null) {
                state.hold(blocked);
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
        var backup =
                em.find(
                        com.dbfleetops.backup.domain.BackupPolicy.class,
                        cluster.getPrimaryDatabaseId());
        if (backup != null && backup.isEnabled()) {
            var job =
                    backup.getLastJobId() == null
                            ? null
                            : em.find(OperationJob.class, backup.getLastJobId());
            if (job == null || job.getStatus() != JobStatus.SUCCEEDED) {
                return "활성 백업 정책의 최근 작업 성공·검증을 확인해야 합니다.";
            }
        }
        var assessment =
                observations
                        .snapshot(cluster.getId(), failover.policy(cluster.getId()))
                        .assessment();
        if (assessment.state() != FailureAssessment.State.HEALTHY) {
            return "HA 관측이 정상으로 확정되지 않았습니다: " + assessment.state();
        }
        var transitions =
                em.createQuery(
                                "select r from TransitionRun r where r.clusterId=:id",
                                TransitionRun.class)
                        .setParameter("id", cluster.getId())
                        .getResultList();
        if (transitions.stream()
                .anyMatch(
                        run ->
                                Set.of("REQUESTED", "EXECUTING", "REQUIRES_INSPECTION")
                                                .contains(run.getState())
                                        || (run.isServiceRestored()
                                                && run.getTargetInstanceId()
                                                        .equals(cluster.getPrimaryInstanceId())
                                                && !"PROTECTED"
                                                        .equals(run.getProtectionState())))) {
            return "전환 또는 새 Primary의 데이터 보호 복구가 완료되지 않았습니다.";
        }
        long activeJobs =
                em.createQuery(
                                "select count(j) from OperationJob j where j.targetDatabaseId=:id"
                                        + " and j.status in :states",
                                Long.class)
                        .setParameter("id", cluster.getPrimaryDatabaseId())
                        .setParameter("states", List.of(JobStatus.QUEUED, JobStatus.RUNNING))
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

    private ReadScalingState state(String id) {
        var state = em.find(ReadScalingState.class, id);
        if (state == null) {
            state = new ReadScalingState(id);
            em.persist(state);
        }
        return state;
    }

    private ReadScalePolicy.Sample sample(ReadScalingState state) {
        if (state.getSampleJson() == null) return null;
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
                state.isEnabled(),
                state.getPolicyVersion(),
                state.getReporterId(),
                state.getCapacityPerReplica(),
                state.getTargetP95Millis(),
                state.getOutSeconds(),
                state.getInSeconds(),
                state.getCooldownSeconds(),
                state.getReason(),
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
