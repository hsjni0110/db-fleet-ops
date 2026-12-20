package com.dbfleetops.backup.application;

import com.dbfleetops.backup.domain.BackupPolicy;
import com.dbfleetops.database.domain.DatabaseStatus;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
@Transactional
public class BackupPolicyService {
    private static final long MIN_INTERVAL_SECONDS = Duration.ofMinutes(1).toSeconds();
    private static final long MAX_INTERVAL_SECONDS = Duration.ofDays(365).toSeconds();
    private static final int MIN_RETENTION_DAYS = 1;
    private static final int MAX_RETENTION_DAYS = 3650;
    private static final int SCHEDULER_BATCH_SIZE = 100;
    private static final Set<JobStatus> IN_PROGRESS_STATUSES =
            Set.of(JobStatus.QUEUED, JobStatus.RUNNING);

    private final EntityManager entityManager;
    private final Clock clock;

    public BackupPolicyService(EntityManager entityManager, Clock clock) {
        this.entityManager = entityManager;
        this.clock = clock;
    }

    public record Input(boolean enabled, long intervalSeconds, int retentionDays) {}

    public BackupPolicy configure(Long databaseId, Input input) {
        validateInput(input);
        ManagedDatabase database =
                entityManager.find(
                        ManagedDatabase.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        if (database == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DB가 없습니다.");
        }
        database.requireActive();
        BackupPolicy policy =
                entityManager.find(BackupPolicy.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        if (policy == null) {
            policy = new BackupPolicy(databaseId);
            entityManager.persist(policy);
        }
        policy.configure(
                input.enabled(), input.intervalSeconds(), input.retentionDays(), clock.instant());
        return policy;
    }

    @Transactional(readOnly = true)
    public BackupPolicy get(Long databaseId) {
        return entityManager.find(BackupPolicy.class, databaseId);
    }

    @Transactional(readOnly = true)
    public List<Long> due() {
        return entityManager
                .createQuery(
                        """
                        select policy.databaseId from BackupPolicy policy
                        where policy.enabled=true and policy.nextDueAt<=:now
                        """,
                        Long.class)
                .setParameter("now", clock.instant())
                .setMaxResults(SCHEDULER_BATCH_SIZE)
                .getResultList();
    }

    public Long tick(Long databaseId) {
        ManagedDatabase database =
                entityManager.find(
                        ManagedDatabase.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        BackupPolicy policy =
                entityManager.find(BackupPolicy.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        if (!canSchedule(database, policy)) {
            return null;
        }
        OperationJob previous = findInProgressJob(policy);
        if (previous != null) {
            return previous.getId();
        }
        OperationJob job = findOrCreateScheduledJob(databaseId, policy);
        policy.scheduled(job.getId(), clock.instant());
        return job.getId();
    }

    public Long requestTransitionBaseline(
            Long databaseId, String transitionId, String sourceInstanceId) {
        ManagedDatabase database =
                entityManager.find(
                        ManagedDatabase.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        BackupPolicy policy =
                entityManager.find(BackupPolicy.class, databaseId, LockModeType.PESSIMISTIC_WRITE);
        if (database == null
                || database.getStatus() != DatabaseStatus.ACTIVE
                || !java.util.Objects.equals(database.getInstanceId(), sourceInstanceId)
                || policy == null
                || !policy.isEnabled()) {
            return null;
        }
        String key = "transition-" + transitionId;
        var existing =
                entityManager
                        .createQuery(
                                "select j from OperationJob j where j.targetDatabaseId=:database"
                                        + " and j.jobType=:type and j.idempotencyKey=:key",
                                OperationJob.class)
                        .setParameter("database", databaseId)
                        .setParameter("type", JobType.BACKUP)
                        .setParameter("key", key)
                        .getResultList();
        if (!existing.isEmpty()) {
            return existing.getFirst().getId();
        }
        var active =
                entityManager
                        .createQuery(
                                "select j.id from OperationJob j where j.targetDatabaseId=:database"
                                        + " and j.jobType=:type and j.status in :states",
                                Long.class)
                        .setParameter("database", databaseId)
                        .setParameter("type", JobType.BACKUP)
                        .setParameter("states", IN_PROGRESS_STATUSES)
                        .setMaxResults(1)
                        .getResultList();
        if (!active.isEmpty()) {
            return null;
        }
        var job =
                OperationJob.create(
                        JobType.BACKUP,
                        databaseId,
                        "transition-protection",
                        key,
                        "{\"protection\":true}",
                        LocalDateTime.now(clock));
        job.captureTarget(
                com.dbfleetops.topology.application.TopologyService.targetVersion(database),
                sourceInstanceId);
        entityManager.persist(job);
        entityManager.flush();
        policy.scheduled(job.getId(), clock.instant());
        return job.getId();
    }

    private void validateInput(Input input) {
        if (input.intervalSeconds() < MIN_INTERVAL_SECONDS
                || input.intervalSeconds() > MAX_INTERVAL_SECONDS
                || input.retentionDays() < MIN_RETENTION_DAYS
                || input.retentionDays() > MAX_RETENTION_DAYS) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "백업 주기는 60초~1년, 보존 기간은 1~3650일이어야 합니다.");
        }
    }

    private boolean canSchedule(ManagedDatabase database, BackupPolicy policy) {
        return policy != null
                && policy.isEnabled()
                && !policy.getNextDueAt().isAfter(clock.instant())
                && database != null
                && database.getStatus() == DatabaseStatus.ACTIVE;
    }

    private OperationJob findInProgressJob(BackupPolicy policy) {
        if (policy.getLastJobId() == null) {
            return null;
        }
        OperationJob previous = entityManager.find(OperationJob.class, policy.getLastJobId());
        return previous != null && IN_PROGRESS_STATUSES.contains(previous.getStatus())
                ? previous
                : null;
    }

    private OperationJob findOrCreateScheduledJob(Long databaseId, BackupPolicy policy) {
        String idempotencyKey = "policy-" + databaseId + "-" + policy.getNextDueAt();
        List<OperationJob> existing =
                entityManager
                        .createQuery(
                                """
select job from OperationJob job where job.targetDatabaseId=:databaseId
and job.jobType=:type and job.idempotencyKey=:key
""",
                                OperationJob.class)
                        .setParameter("databaseId", databaseId)
                        .setParameter("type", JobType.BACKUP)
                        .setParameter("key", idempotencyKey)
                        .getResultList();
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        OperationJob job =
                OperationJob.create(
                        JobType.BACKUP,
                        databaseId,
                        "backup-policy",
                        idempotencyKey,
                        "{\"protection\":true}",
                        LocalDateTime.now(clock));
        entityManager.persist(job);
        entityManager.flush();
        return job;
    }
}
