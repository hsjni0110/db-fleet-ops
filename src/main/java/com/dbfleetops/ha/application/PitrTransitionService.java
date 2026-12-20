package com.dbfleetops.ha.application;

import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.recovery.RecoveryRules;
import com.dbfleetops.recovery.RecoveryRun;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** PITR 승인 근거를 현재 클러스터와 대조하고 기존 전환 Job에 연결한다. */
@Service
@Transactional
public class PitrTransitionService {
    private final EntityManager em;
    private final RecoveryRules rules;
    private final ObjectMapper json;
    private final Clock clock;

    public PitrTransitionService(
            EntityManager em, RecoveryRules rules, ObjectMapper json, Clock clock) {
        this.em = em;
        this.rules = rules;
        this.json = json;
        this.clock = clock;
    }

    public void captureApproval(RecoveryRun recovery) {
        var clusters =
                em.createQuery(
                                "select c from DatabaseCluster c where c.primaryDatabaseId=:id",
                                DatabaseCluster.class)
                        .setParameter("id", recovery.getDatabaseId())
                        .getResultList();
        if (clusters.size() != 1) {
            // 기존 비관리형 복구의 검증·승인은 유지하되 자동 서비스 연결 근거로 사용하지 않는다.
            recovery.captureApprovalTopology(null, 0);
            return;
        }
        // 승인에는 관측한 버전을 기록한다. 실행 시 다시 대조하므로 Cluster 잠금은 불필요하다.
        var cluster = clusters.getFirst();
        recovery.captureApprovalTopology(cluster.getId(), cluster.getTopologyVersion());
    }

    public record Acceptance(String requestId, boolean excludedData, boolean reprocessing) {}

    public TransitionRun request(RecoveryRun recovery, Acceptance acceptance) {
        em.lock(recovery, LockModeType.PESSIMISTIC_WRITE);
        if (acceptance == null || !acceptance.excludedData() || !acceptance.reprocessing()) {
            throw conflict("제외 데이터와 재처리 영향을 명시적으로 확인해야 합니다.");
        }
        requireRequestId(acceptance.requestId());
        var previous = em.find(TransitionRun.class, acceptance.requestId());
        if (previous != null
                && previous.isServiceRestored()
                && previous.getIntent() == TransitionGate.Intent.PITR_CUTOVER
                && Objects.equals(previous.getRecoveryRunId(), recovery.getId())
                && Objects.equals(previous.getTargetInstanceId(), recovery.getCandidateId())) {
            return previous;
        }
        if (!recovery.hasCurrentApproval(clock.instant())
                || recovery.getApprovalClusterId() == null) {
            throw conflict("현재 클러스터에 연결된 10분 이내 전환 승인이 필요합니다.");
        }
        var cluster =
                em.find(
                        DatabaseCluster.class,
                        recovery.getApprovalClusterId(),
                        LockModeType.PESSIMISTIC_WRITE);
        requireCurrentBinding(recovery, cluster);
        if (previous != null) {
            requireRequestedApproval(previous, recovery, cluster);
            return previous;
        }
        var source = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        var deployment = em.find(InstanceDeployment.class, cluster.getPrimaryInstanceId());
        var target = em.find(DatabaseInstance.class, recovery.getCandidateId());
        if (source == null
                || deployment == null
                || !"mysql-8.4.13".equals(deployment.getProfileId())
                || target == null
                || !"RECOVERY".equals(target.getPurpose())
                || !"FLEETOPS_MANAGED".equals(target.getOwnership())
                || !cluster.getHostId().equals(target.getHostId())
                || cluster.getProxyRuntimeId() == null) {
            throw conflict("동일 호스트의 관리형 8.4 복구본과 서비스 접속점이 필요합니다.");
        }
        String id = acceptance.requestId();
        var job =
                OperationJob.create(
                        JobType.TRANSITION,
                        recovery.getDatabaseId(),
                        "operator",
                        id,
                        id,
                        LocalDateTime.now(clock));
        em.persist(job);
        em.flush();
        var transition =
                new TransitionRun(
                        id,
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.PITR_CUTOVER,
                        source.getId(),
                        source.getServerUuid(),
                        target.getId(),
                        target.getServerUuid(),
                        cluster.getTopologyVersion(),
                        0);
        transition.bindRecovery(
                recovery.getId(),
                acceptance.excludedData(),
                acceptance.reprocessing(),
                approvalSnapshot(recovery).toString());
        em.persist(transition);
        return transition;
    }

    /** 대기 중 재승인이 발생해도 기존 요청의 승인 내용을 바꿔 사용하지 않는다. */
    public void requireRequestedApproval(
            TransitionRun transition, RecoveryRun recovery, DatabaseCluster cluster) {
        requireRequestedApprovalAt(transition, recovery, cluster, clock.instant());
    }

    private void requireRequestedApprovalAt(
            TransitionRun transition, RecoveryRun recovery, DatabaseCluster cluster, Instant at) {
        requireCurrentBindingAt(recovery, cluster, at);
        try {
            if (transition.getIntent() != TransitionGate.Intent.PITR_CUTOVER
                    || !Objects.equals(transition.getClusterId(), cluster.getId())
                    || transition.getTopologyVersion() != cluster.getTopologyVersion()
                    || !Objects.equals(transition.getRecoveryRunId(), recovery.getId())
                    || !Objects.equals(transition.getTargetInstanceId(), recovery.getCandidateId())
                    || transition.getRecoveryApprovalJson() == null
                    || !json.readTree(approvalSnapshot(recovery).toString())
                            .equals(json.readTree(transition.getRecoveryApprovalJson()))) {
                throw conflict("요청 당시 승인 내용 변경 · 새 전환 요청이 필요합니다.");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw conflict("요청 당시 승인 근거 형식 오류");
        }
    }

    private com.fasterxml.jackson.databind.JsonNode approvalSnapshot(RecoveryRun recovery) {
        return json.valueToTree(
                Map.of(
                        "candidateVersion", recovery.getCandidateVersion(),
                        "approvedAt", recovery.getApprovedAt().toString(),
                        "expiresAt", recovery.getApprovalExpiresAt().toString(),
                        "clusterId", recovery.getApprovalClusterId(),
                        "topologyVersion", recovery.getApprovalTopologyVersion(),
                        "planJson", recovery.getPlanJson(),
                        "expectations", recovery.getExpectations()));
    }

    public void requireCurrentBinding(RecoveryRun recovery, DatabaseCluster cluster) {
        requireCurrentBindingAt(recovery, cluster, clock.instant());
    }

    private void requireCurrentBindingAt(
            RecoveryRun recovery, DatabaseCluster cluster, Instant at) {
        if (recovery == null || !"RESUME_SERVICE".equals(recovery.getPurpose())) {
            throw conflict("서비스 재개 목적의 복구 승인만 전환할 수 있습니다.");
        }
        if (cluster == null
                || !Objects.equals(cluster.getId(), recovery.getApprovalClusterId())
                || cluster.getTopologyVersion() != recovery.getApprovalTopologyVersion()) {
            throw conflict("승인 이후 토폴로지 변경 · 재검증과 재승인이 필요합니다.");
        }
        if (!recovery.hasCurrentApproval(at)
                || !Objects.equals(recovery.getCandidateId(), recovery.getApprovalCandidateId())
                || !Objects.equals(
                        recovery.getCandidateVersion(), recovery.getApprovalCandidateVersion())) {
            throw conflict("복구본 변경 또는 승인 만료 · 재검증과 재승인이 필요합니다.");
        }
        try {
            var backup = json.readTree(recovery.getPlanJson()).path("backupSource");
            if (!"8.4.13".equals(backup.path("serverVersion").asText())
                    || !rules.matches(recovery.getDatabaseId(), backup.path("rules"))) {
                throw conflict("복구 프로필 또는 검증 규칙 변경 · 새 계획과 승인이 필요합니다.");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw conflict("복구 승인 계획 형식 오류");
        }
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    public String rejection(TransitionRun run, DatabaseCluster cluster) {
        if (run.getIntent() != TransitionGate.Intent.PITR_CUTOVER) return null;
        try {
            requireRequestedApproval(
                    run, em.find(RecoveryRun.class, run.getRecoveryRunId()), cluster);
            return null;
        } catch (ResponseStatusException invalid) {
            return invalid.getReason();
        }
    }

    public Map<String, Object> parameters(TransitionRun run) {
        try {
            var proof = json.readTree(run.getRecoveryApprovalJson());
            var plan = json.readTree(proof.path("planJson").asText());
            return Map.of(
                    "candidateId",
                    run.getTargetInstanceId(),
                    "schema",
                    plan.path("schema").asText(),
                    "plan",
                    plan,
                    "backup",
                    plan.path("backupSource"),
                    "approvedFingerprint",
                    proof.path("candidateVersion").asText(),
                    "approvalExpiresAt",
                    proof.path("expiresAt").asText());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw conflict("요청 당시 승인 근거 형식 오류");
        }
    }

    public TransitionGate.Approval approval(
            TransitionRun run,
            DatabaseCluster cluster,
            com.fasterxml.jackson.databind.JsonNode result) {
        if (run.getIntent() != TransitionGate.Intent.PITR_CUTOVER
                || !result.path("pitrVerified").asBoolean()) return null;
        var recovery = em.find(RecoveryRun.class, run.getRecoveryRunId());
        try {
            var completed = completionTime(result);
            if (completed == null) return null;
            requireRequestedApprovalAt(run, recovery, cluster, completed);
            var plan = json.readTree(recovery.getPlanJson());
            var binding =
                    new TransitionGate.Binding(
                            recovery.getId(),
                            recovery.getCandidateId(),
                            recovery.getCandidateVersion(),
                            recovery.getCandidateVersion(),
                            plan.path("backupSource").path("rules").toString(),
                            run.getTopologyVersion(),
                            plan.path("schema").asText(),
                            plan.path("transactions").toString());
            return new TransitionGate.Approval(
                    binding,
                    binding,
                    recovery.getApprovalExpiresAt(),
                    true,
                    run.isExcludedDataAccepted(),
                    run.isReprocessingAccepted());
        } catch (ResponseStatusException
                | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

    public Instant completionTime(com.fasterxml.jackson.databind.JsonNode result) {
        try {
            var started = Instant.parse(result.path("stages").path("WRITE_PAUSE_STARTED").asText());
            var completed = Instant.parse(result.path("stages").path("SERVICE_COMMITTED").asText());
            if (completed.isBefore(started)
                    || completed.isAfter(started.plusSeconds(30))
                    || completed.isAfter(clock.instant())) return null;
            return completed;
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    public void switched(TransitionRun run) {
        em.find(RecoveryRun.class, run.getRecoveryRunId()).switched();
    }

    private void requireRequestId(String requestId) {
        try {
            if (requestId == null || !UUID.fromString(requestId).toString().equals(requestId)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "전환 요청 UUID가 필요합니다.");
        }
    }
}
