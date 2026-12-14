package com.dbfleetops.operation.workflow.adapter.integration;

import com.dbfleetops.backup.application.ArtifactRetentionService;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskStatus;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.topology.application.InstanceProvisioningService;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/safety")
public class OperationSafetyController {
    private final EntityManager em;
    private final ArtifactRetentionService retention;
    private final InstanceProvisioningService provisioning;
    private final com.dbfleetops.replication.application.ReplicaOperationService replicas;

    public OperationSafetyController(
            EntityManager em,
            InstanceProvisioningService provisioning,
            ArtifactRetentionService retention,
            com.dbfleetops.replication.application.ReplicaOperationService replicas) {
        this.replicas = replicas;
        this.retention = retention;
        this.em = em;
        this.provisioning = provisioning;
    }

    public record TaskView(
            Long taskId,
            String status,
            boolean cancellationRequested,
            String reason,
            String errorCode,
            boolean reservationHeld) {}

    @GetMapping
    @Transactional(readOnly = true)
    public List<TaskView> view(@PathVariable Long jobId) {
        return tasks(jobId, false).stream()
                .map(
                        t ->
                                new TaskView(
                                        t.getId(),
                                        t.getStatus().name(),
                                        t.isCancellationRequested(),
                                        t.getErrorMessage(),
                                        t.getErrorCode(),
                                        em.find(OperationReservation.class, "task-" + t.getId())
                                                != null))
                .toList();
    }

    @PostMapping("/cancel")
    @Transactional
    public List<TaskView> cancel(@PathVariable Long jobId) {
        var current = tasks(jobId, true);
        var job = em.find(OperationJob.class, jobId, LockModeType.PESSIMISTIC_WRITE);
        if (job == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Job이 없습니다.");
        if (job.getStatus() != JobStatus.RUNNING && job.getStatus() != JobStatus.QUEUED)
            return view(jobId);
        if (current.isEmpty() && job.getStatus() == JobStatus.RUNNING)
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "단계 시작 중입니다. Task 배정 후 취소 요청하세요.");
        job.requestCancellation();
        boolean active =
                current.stream()
                        .anyMatch(
                                t ->
                                        t.getStatus() == OperationTaskStatus.RUNNING
                                                || t.getStatus()
                                                        == OperationTaskStatus.RECONCILING);
        for (var task : current) {
            if (task.getStatus() == OperationTaskStatus.RUNNING
                    || task.getStatus() == OperationTaskStatus.QUEUED)
                task.requestCancellation(LocalDateTime.now());
        }
        if (!active) {
            job.cancel(LocalDateTime.now());
            provisioning.cancelBeforeExecution(job, current);
            retention.cancelBeforeExecution(job, current);
            replicas.cancelBeforeExecution(job, current);
        }
        return view(jobId);
    }

    private List<OperationTask> tasks(Long id, boolean lock) {
        var query =
                em.createQuery(
                                "select t from OperationTask t where t.operationJobId=:job order by"
                                        + " t.id",
                                OperationTask.class)
                        .setParameter("job", id);
        if (lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultList();
    }
}
