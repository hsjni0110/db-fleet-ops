package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.backup.application.BackupArtifactService;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskStatus;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Set;

/** 참조 해제는 파일·복구본·작업 이력을 삭제하지 않는다. */
@Service
@Transactional
public class RecoveryArtifactReferences {
    private static final Set<OperationTaskStatus> UNFINISHED_TASK_STATUSES =
            Set.of(
                    OperationTaskStatus.QUEUED,
                    OperationTaskStatus.RUNNING,
                    OperationTaskStatus.RECONCILING);

    private final EntityManager entityManager;
    private final BackupArtifactService artifacts;
    private final ObjectMapper objectMapper;

    public RecoveryArtifactReferences(
            EntityManager entityManager,
            BackupArtifactService artifacts,
            ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.artifacts = artifacts;
        this.objectMapper = objectMapper;
    }

    private void requireStopped(Long jobId) {
        if (jobId == null) {
            return;
        }
        for (var task :
                entityManager
                        .createQuery(
                                "select t from OperationTask t where t.operationJobId=:job",
                                OperationTask.class)
                        .setParameter("job", jobId)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList()) {
            state(!UNFINISHED_TASK_STATUSES.contains(task.getStatus()), "진행 또는 종료 불명 Task가 있습니다.");
            var reservation =
                    entityManager.find(OperationReservation.class, "task-" + task.getId());
            state(reservation == null || reservation.isRetained(), "실행 종료를 확인하지 못한 예약이 있습니다.");
        }
    }

    private void release(String input, String owner, String field) {
        try {
            var backup = objectMapper.readTree(input).path(field);
            long artifactId = backup.path("artifactId").asLong();
            if (artifactId > 0) {
                artifacts.release(artifactId, owner);
            }
        } catch (IOException e) {
            throw new IllegalStateException("복구 참조 형식 오류", e);
        }
    }

    public RecoveryRun releaseRun(Long databaseId, Long id) {
        var run = entityManager.find(RecoveryRun.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (run == null || !run.getDatabaseId().equals(databaseId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        state(!run.running(), "진행 중 복구의 참조는 해제할 수 없습니다.");
        for (var work :
                entityManager
                        .createQuery(
                                "select w from RecoveryWork w where w.runId=:id",
                                RecoveryWork.class)
                        .setParameter("id", id)
                        .getResultList()) {
            requireStopped(work.getJobId());
        }
        run.releaseArtifacts();
        release(run.getPlanJson(), "run-" + id, "backupSource");
        return run;
    }

    public void releasePreparation(Long databaseId, Long id) {
        var work = entityManager.find(RecoveryWork.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (work == null || !work.getDatabaseId().equals(databaseId) || work.getRunId() != null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        state(!"PENDING".equals(work.getStatus()), "준비 실행 중에는 참조를 해제할 수 없습니다.");
        requireStopped(work.getJobId());
        release(work.getRequestJson(), "preparation-" + id, "backup");
        work.failed("백업 참조 해제 · 새 계획 필요");
    }
}
