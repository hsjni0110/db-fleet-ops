package com.dbfleetops.backup.application;

import com.dbfleetops.backup.domain.BackupArtifact;
import com.dbfleetops.backup.domain.BackupPolicy;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 삭제 결정과 복구 참조는 같은 산출물 행 잠금으로 직렬화한다. */
@Service
@Transactional
public class ArtifactRetentionService {
    private static final Set<String> RETIRABLE_STATES = Set.of("AVAILABLE", "VALIDATED", "INVALID");

    private final EntityManager entityManager;
    private final BackupArtifactService artifacts;
    private final ObjectMapper objectMapper;

    public ArtifactRetentionService(
            EntityManager entityManager,
            BackupArtifactService artifacts,
            ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.artifacts = artifacts;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> retire(Long databaseId, Long artifactId, String requestId) {
        validateRequestId(requestId);
        BackupArtifact artifact = lockArtifact(artifactId);
        if (!Objects.equals(artifact.getDatabaseId(), databaseId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (requestId.equals(artifact.getRetireRequestId())) {
            return retirementView(artifact);
        }
        requireRetirable(artifact, entityManager.find(BackupPolicy.class, databaseId));
        OperationJob job =
                OperationJob.create(
                        JobType.ARTIFACT_RETIRE,
                        databaseId,
                        "operator",
                        requestId,
                        artifactId.toString(),
                        LocalDateTime.now());
        entityManager.persist(job);
        entityManager.flush();
        artifact.deleting(job.getId(), requestId);
        return retirementView(artifact);
    }

    public void cancelBeforeExecution(OperationJob job, List<OperationTask> tasks) {
        if (job.getJobType() != JobType.ARTIFACT_RETIRE
                || tasks.stream().anyMatch(task -> task.getExecutionAttempt() != 0)) {
            return;
        }
        BackupArtifact artifact = lockArtifact(Long.valueOf(job.getRequestPayload()));
        if (!isCurrentRetirement(artifact, job)) {
            return;
        }
        for (OperationTask task : tasks) {
            if (entityManager.find(OperationReservation.class, reservationKey(task)) != null) {
                return;
            }
        }
        artifact.cancelUnstartedRetirement();
    }

    public void start(OperationJob job) {
        BackupArtifact artifact = lockArtifact(Long.valueOf(job.getRequestPayload()));
        if (!isCurrentRetirement(artifact, job) || artifacts.hasReferences(artifact.getId())) {
            throw blocked("정리 대상 변경");
        }
        if (hasDispatchedTask(job.getId())) {
            return;
        }
        JsonNode payload =
                objectMapper
                        .createObjectNode()
                        .put("artifactId", artifact.getId())
                        .put("hostId", artifact.getHostId())
                        .put("file", artifact.getFilePath())
                        .put("checksum", artifact.getChecksum());
        entityManager.persist(
                OperationTask.createForJob(
                        artifact.getAgentId(),
                        job.getId(),
                        OperationTaskType.MYSQL_ARTIFACT_DELETE,
                        payload.toString()));
    }

    public String admit(OperationTask task, OperationJob job) {
        if (job.getJobType() != JobType.ARTIFACT_RETIRE) {
            return "정리 Job 종류 불일치";
        }
        BackupArtifact artifact = lockArtifact(Long.valueOf(job.getRequestPayload()));
        ManagedHost host =
                entityManager.find(
                        ManagedHost.class, artifact.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        if (!ownsRetirement(host, artifact, task, job)) {
            return "정리 소유권·참조 상태 변경";
        }
        String payloadError = validateCommand(task, artifact);
        if (payloadError != null) {
            return payloadError;
        }
        String reservationKey = reservationKey(task);
        if (entityManager.find(OperationReservation.class, reservationKey) != null) {
            return "이전 정리 실행 확인 필요";
        }
        entityManager.persist(
                new OperationReservation(
                        reservationKey,
                        artifact.getHostId(),
                        "artifact-" + artifact.getId(),
                        OperationKind.RETIRE,
                        ResourceRequirements.NONE));
        return null;
    }

    public void result(OperationTask task, String resultJson) {
        OperationJob job =
                entityManager.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        BackupArtifact artifact = lockArtifact(Long.valueOf(job.getRequestPayload()));
        try {
            requireDeletionProof(artifact, objectMapper.readTree(resultJson));
            completeRetirement(artifact, job);
        } catch (Exception failure) {
            markRetirementUnknown(artifact, job);
        }
    }

    private void requireRetirable(BackupArtifact artifact, BackupPolicy policy) {
        if (artifacts.hasReferences(artifact.getId())) {
            throw blocked("복구가 참조 중인 백업·로그는 삭제할 수 없습니다.");
        }
        if (policy == null || !policy.isExpired(artifact.getCreatedAt(), Instant.now())) {
            throw blocked("보존 기간이 지나지 않았습니다.");
        }
        if (!RETIRABLE_STATES.contains(artifact.getState()) || artifact.getHostId() == null) {
            throw blocked("출처와 정리 상태 확인이 필요합니다.");
        }
    }

    private boolean ownsRetirement(
            ManagedHost host, BackupArtifact artifact, OperationTask task, OperationJob job) {
        return host != null
                && Objects.equals(host.getAgentId(), task.getAgentId())
                && Objects.equals(artifact.getAgentId(), task.getAgentId())
                && isCurrentRetirement(artifact, job)
                && !artifacts.hasReferences(artifact.getId());
    }

    private boolean isCurrentRetirement(BackupArtifact artifact, OperationJob job) {
        return "DELETING".equals(artifact.getState())
                && Objects.equals(artifact.getRetireJobId(), job.getId());
    }

    private String validateCommand(OperationTask task, BackupArtifact artifact) {
        try {
            JsonNode payload = objectMapper.readTree(task.getParametersJson());
            if (payload.path("artifactId").asLong() != artifact.getId()
                    || !artifact.getHostId().equals(payload.path("hostId").asText())
                    || !artifact.getFilePath().equals(payload.path("file").asText())
                    || !artifact.getChecksum().equals(payload.path("checksum").asText())) {
                return "정리 명령 내용 변경";
            }
            return null;
        } catch (Exception invalid) {
            return "정리 명령 형식 오류";
        }
    }

    private void requireDeletionProof(BackupArtifact artifact, JsonNode result) {
        if (!"DELETED".equals(result.path("state").asText())
                || result.path("artifactId").asLong() != artifact.getId()
                || !artifact.getHostId().equals(result.path("hostId").asText())) {
            throw new IllegalArgumentException();
        }
    }

    private void completeRetirement(BackupArtifact artifact, OperationJob job) {
        artifact.deleted();
        entityManager
                .createQuery(
                        "update BinlogSegment segment set segment.state='DELETED' where"
                                + " segment.artifactId=:id")
                .setParameter("id", artifact.getId())
                .executeUpdate();
        if (job.getStatus() == JobStatus.RUNNING) {
            job.succeed(LocalDateTime.now(), "백업·로그 정리 완료 · 작업 이력 보존");
        }
    }

    private void markRetirementUnknown(BackupArtifact artifact, OperationJob job) {
        artifact.warning("파일 정리 미확인 · 실행 기록과 파일 확인 필요");
        if (job.getStatus() == JobStatus.RUNNING) {
            job.fail(LocalDateTime.now(), "ARTIFACT_RETIRE_UNKNOWN", artifact.getReason());
        }
    }

    private boolean hasDispatchedTask(Long jobId) {
        return !entityManager
                .createQuery(
                        "select task from OperationTask task where task.operationJobId=:job",
                        OperationTask.class)
                .setParameter("job", jobId)
                .getResultList()
                .isEmpty();
    }

    private BackupArtifact lockArtifact(Long artifactId) {
        BackupArtifact artifact =
                entityManager.find(
                        BackupArtifact.class, artifactId, LockModeType.PESSIMISTIC_WRITE);
        if (artifact == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return artifact;
    }

    private void validateRequestId(String requestId) {
        try {
            UUID.fromString(requestId);
        } catch (Exception invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "정리 요청 UUID가 필요합니다.");
        }
    }

    private Map<String, Object> retirementView(BackupArtifact artifact) {
        return Map.of("jobId", artifact.getRetireJobId(), "state", artifact.getState());
    }

    private String reservationKey(OperationTask task) {
        return "task-" + task.getId();
    }

    private ResponseStatusException blocked(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
