package com.dbfleetops.operation.workflow.adapter.integration;

import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

import com.dbfleetops.backup.application.ArtifactRetentionService;
import com.dbfleetops.database.domain.DatabaseStatus;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.shared.application.required.OperationSafety;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
import com.dbfleetops.topology.application.InstanceProvisioningService;
import com.dbfleetops.topology.application.TopologyService;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceObservation;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;

@Component
@Transactional
public class OperationSafetyAdapter implements OperationSafety {
    private static final Duration SOURCE_OBSERVATION_FRESHNESS = Duration.ofSeconds(15);
    private static final long BYTES_PER_GIBIBYTE = 1024L * 1024 * 1024;
    private static final ResourceRequirements ISOLATED_RESTORE_RESOURCES =
            new ResourceRequirements(1, BYTES_PER_GIBIBYTE, 10 * BYTES_PER_GIBIBYTE);

    private final EntityManager em;
    private final TopologyService topology;
    private final InstanceProvisioningService provisioning;
    private final ArtifactRetentionService retention;
    private final com.dbfleetops.replication.application.ReplicaOperationService replicas;
    private final com.dbfleetops.ha.application.TransitionService transitions;
    private final OperationGuard guard = new OperationGuard();

    public OperationSafetyAdapter(
            EntityManager em,
            TopologyService topology,
            InstanceProvisioningService provisioning,
            ArtifactRetentionService retention,
            com.dbfleetops.replication.application.ReplicaOperationService replicas,
            com.dbfleetops.ha.application.TransitionService transitions) {
        this.transitions = transitions;
        this.replicas = replicas;
        this.retention = retention;
        this.em = em;
        this.topology = topology;
        this.provisioning = provisioning;
    }

    public void captureTarget(OperationTask task) {
        if (task.getTaskType() == OperationTaskType.COLLECT_LINUX_STATUS
                || task.getOperationJobId() == null) return;
        var job = em.find(OperationJob.class, task.getOperationJobId());
        if (job == null) return;
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (db != null) task.captureTarget(topology.targetVersion(db), db.getInstanceId());
    }

    public String admit(OperationTask task) {
        if (task.getTaskType() == OperationTaskType.COLLECT_LINUX_STATUS) return null;
        if (task.getOperationJobId() == null) return "Job에 연결되지 않은 DB 변경 명령입니다.";
        var job = em.find(OperationJob.class, task.getOperationJobId());
        if (job == null || job.isCancellationRequested() || job.getStatus() != JobStatus.RUNNING)
            return "실행 중인 Job에 연결된 명령만 허용합니다.";
        var type = task.getTaskType();
        if (type == OperationTaskType.MYSQL_TRANSITION) return transitions.admit(task, job);
        if (type == OperationTaskType.MYSQL_REPLICA_CREATE
                || type == OperationTaskType.MYSQL_REPLICA_RETIRE) return replicas.admit(task, job);
        if (type == OperationTaskType.MYSQL_ARTIFACT_DELETE) return retention.admit(task, job);
        if (type == OperationTaskType.MYSQL_INSTANCE_PROVISION
                || type == OperationTaskType.MYSQL_INSTANCE_RETIRE)
            return provisioning.admit(task, job);
        boolean backup =
                type == OperationTaskType.MYSQL_LOGICAL_BACKUP
                        || type == OperationTaskType.MYSQL_RESTORE_VERIFY;
        if (backup != (job.getJobType() == JobType.BACKUP)
                || (!backup && job.getJobType() != JobType.RECOVERY)) return "Job과 Task 종류가 다릅니다.";
        ObjectNode parameters;
        try {
            var node = new ObjectMapper().readTree(task.getParametersJson());
            if (!(node instanceof ObjectNode object)) return "Task 입력은 JSON 객체여야 합니다.";
            parameters = object;
        } catch (Exception invalid) {
            return "Task JSON 형식이 올바르지 않습니다.";
        }
        boolean archivedPreparation = isArchivedPreparation(type, parameters);
        boolean isolated = isIsolatedTask(type, parameters);
        if (isolated && parameters.path("candidateId").asText().isBlank())
            return "복구 대상 식별자가 없습니다.";
        var boundDatabase =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (boundDatabase == null) return "DB 대상이 없습니다.";
        if (boundDatabase.getStatus() != DatabaseStatus.ACTIVE) return "사용 가능하거나 활성 상태인 DB가 아닙니다.";
        if (!topology.targetVersion(boundDatabase).equals(task.getExpectedTopologyVersion())
                || !Objects.equals(boundDatabase.getInstanceId(), task.getExpectedInstanceId()))
            return "명령 생성 이후 topology 버전 또는 물리 인스턴스가 변경되었습니다.";
        if (!isolated
                && (!parameters.path("host").asText().equals(boundDatabase.getHost())
                        || parameters.path("port").asInt() != boundDatabase.getPort()
                        || parameters.path("databaseId").asLong() != job.getTargetDatabaseId()))
            return "명령의 실제 연결 대상이 Job 대상과 다릅니다.";
        if (backup
                && !parameters
                        .path(
                                type == OperationTaskType.MYSQL_LOGICAL_BACKUP
                                        ? "databaseName"
                                        : "sourceDatabaseName")
                        .asText()
                        .equals(boundDatabase.getDatabaseName())) return "명령의 스키마가 Job 대상과 다릅니다.";
        OperationKind kind =
                switch (type) {
                    case MYSQL_LOGICAL_BACKUP -> OperationKind.BACKUP;
                    case MYSQL_RESTORE_VERIFY, MYSQL_RECOVERY_RESTORE, MYSQL_RECOVERY_REPLAY ->
                            OperationKind.RESTORE;
                    default -> OperationKind.DIAGNOSE;
                };
        ResourceRequirements request = requiredResources(type, isolated);
        String blocked =
                admit(
                        "task-" + task.getId(),
                        job,
                        task.getAgentId(),
                        kind,
                        request,
                        task.getCreatedAt(),
                        reservationTarget(parameters, isolated, archivedPreparation));
        if (blocked == null && backup) {
            bindBackupSource(task, job, parameters);
        }
        return blocked;
    }

    private boolean isArchivedPreparation(OperationTaskType type, ObjectNode parameters) {
        return (type == OperationTaskType.MYSQL_RECOVERY_PLAN
                        || type == OperationTaskType.MYSQL_RECOVERY_CATALOG)
                && parameters.path("archiveId").asText().matches("archive-[0-9]+");
    }

    private boolean isIsolatedTask(OperationTaskType type, ObjectNode parameters) {
        return (type == OperationTaskType.MYSQL_RESTORE_VERIFY
                        && parameters.path("isolated").asBoolean())
                || type == OperationTaskType.MYSQL_RECOVERY_RESTORE
                || type == OperationTaskType.MYSQL_RECOVERY_REPLAY
                || type == OperationTaskType.MYSQL_RECOVERY_VERIFY;
    }

    private ResourceRequirements requiredResources(OperationTaskType type, boolean isolated) {
        if (type == OperationTaskType.MYSQL_RECOVERY_RESTORE
                || (type == OperationTaskType.MYSQL_RESTORE_VERIFY && isolated)) {
            return ISOLATED_RESTORE_RESOURCES;
        }
        return ResourceRequirements.NONE;
    }

    private String reservationTarget(
            ObjectNode parameters, boolean isolated, boolean archivedPreparation) {
        if (isolated) {
            return parameters.path("candidateId").asText();
        }
        if (archivedPreparation) {
            return "artifact-" + parameters.path("backup").path("artifactId").asLong();
        }
        return null;
    }

    private void bindBackupSource(OperationTask task, OperationJob job, ObjectNode parameters) {
        ManagedDatabase database = em.find(ManagedDatabase.class, job.getTargetDatabaseId());
        DatabaseInstance instance =
                database.getInstanceId() == null
                        ? null
                        : em.find(DatabaseInstance.class, database.getInstanceId());
        if (instance == null) {
            throw new IllegalStateException("관측된 백업 출처가 없습니다.");
        }
        parameters.put("expectedServerUuid", instance.getServerUuid());
        task.bindParameters(parameters.toString());
    }

    public String admitConfiguration(OperationJob job) {
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (db == null
                || !topology.targetVersion(db).equals(job.getExpectedTopologyVersion())
                || !Objects.equals(db.getInstanceId(), job.getExpectedInstanceId()))
            return "설정 명령 생성 이후 topology 또는 물리 인스턴스가 변경되었습니다.";
        return admit(
                "job-" + job.getId(),
                job,
                db == null ? null : db.getAssignedAgentId(),
                OperationKind.CONFIGURE,
                ResourceRequirements.NONE,
                job.getCreatedAt(),
                null);
    }

    private String admit(
            String command,
            OperationJob job,
            Long agentId,
            OperationKind kind,
            ResourceRequirements request,
            LocalDateTime createdAt,
            String isolatedTarget) {
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (db != null && db.getStatus() != DatabaseStatus.ACTIVE) return "비활성 DB 작업은 차단합니다.";
        if (db == null || agentId == null || !agentId.equals(db.getAssignedAgentId()))
            return "DB 호스트 배정이 변경되었습니다.";
        if (db.getInstanceId() != null && isolatedTarget == null)
            em.find(DatabaseInstance.class, db.getInstanceId(), LockModeType.PESSIMISTIC_WRITE);
        var hosts =
                em.createQuery(
                                "select h from ManagedHost h where h.agentId=:agent",
                                ManagedHost.class)
                        .setParameter("agent", agentId)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList();
        if (hosts.isEmpty()) return "호스트 등록이 필요합니다.";
        var host = hosts.getFirst();
        if (db.getUpdatedAt() != null && db.getUpdatedAt().isAfter(createdAt))
            return "명령 생성 후 DB 연결 정보가 변경되었습니다.";
        var existing = em.find(OperationReservation.class, command);
        if (existing != null) return "이전 실행 기록 확인이 필요합니다.";
        var observation = em.find(InstanceObservation.class, db.getId());
        String version = topology.targetVersion(db);
        boolean fresh =
                observation != null
                        && observation
                                .getObservedAt()
                                .isAfter(Instant.now().minus(SOURCE_OBSERVATION_FRESHNESS))
                        && "UP".equals(observation.getStatus())
                        && version.equals(observation.getTargetVersion())
                        && host.getId().equals(observation.getObserverHostId());
        String target =
                isolatedTarget != null
                        ? isolatedTarget
                        : (db.getInstanceId() == null
                                ? "database-" + db.getId()
                                : db.getInstanceId());
        if (isolatedTarget != null) fresh = true;
        var reservations =
                em.createQuery(
                                "select r from OperationReservation r where r.hostId=:host or"
                                        + " r.targetId=:target",
                                OperationReservation.class)
                        .setParameter("host", host.getId())
                        .setParameter("target", target)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList();
        var active =
                reservations.stream()
                        .filter(r -> r.getTargetId().equals(target) && !r.isRetained())
                        .map(r -> r.isUncertain() ? OperationKind.UNKNOWN : r.getKind())
                        .toList();
        var hostReservations =
                reservations.stream().filter(r -> r.getHostId().equals(host.getId())).toList();
        var reserved =
                new ResourceRequirements(
                        hostReservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                        hostReservations.stream()
                                .mapToLong(OperationReservation::getMemoryBytes)
                                .reduce(0, Math::addExact),
                        hostReservations.stream()
                                .mapToLong(OperationReservation::getStorageBytes)
                                .reduce(0, Math::addExact));
        var budget =
                new ResourceRequirements(
                        host.getCpuBudget(),
                        host.getMemoryBudgetBytes(),
                        host.getStorageBudgetBytes());
        var decision =
                guard.evaluate(
                        new OperationIntent(kind, host.getId(), target, version, command, request),
                        new ResourceSnapshot(
                                false, host.getId(), version, fresh, active, budget, reserved));
        if (!decision.allowed()) return decision.reason();
        em.persist(new OperationReservation(command, host.getId(), target, kind, request));
        return null;
    }

    public void configurationFinished(Long id, boolean verified) {
        finish("job-" + id, verified, false);
    }

    public void taskFinished(OperationTask task, boolean verified) {
        if (task.getTaskType() == OperationTaskType.MYSQL_TRANSITION) {
            if (!verified) transitions.applyTaskResult(task, false);
            return;
        }
        if (task.getTaskType() == OperationTaskType.MYSQL_REPLICA_CREATE
                || task.getTaskType() == OperationTaskType.MYSQL_REPLICA_RETIRE) {
            var job = em.find(OperationJob.class, task.getOperationJobId());
            if (!verified
                    || task.isCancellationRequested()
                    || (job != null && job.isCancellationRequested()))
                replicas.result(task, verified);
            return;
        }
        if (task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_PROVISION
                || task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_RETIRE) {
            var job = em.find(OperationJob.class, task.getOperationJobId());
            if (!verified
                    || task.isCancellationRequested()
                    || (job != null && job.isCancellationRequested()))
                provisioning.applyTaskResult(task, verified);
            return;
        }
        if (!verified) {
            if ("TASK_EXECUTION_REJECTED".equals(task.getErrorCode()))
                finish("task-" + task.getId(), true, false);
            else {
                var reservation =
                        em.find(
                                OperationReservation.class,
                                "task-" + task.getId(),
                                LockModeType.PESSIMISTIC_WRITE);
                if (reservation != null) reservation.markUncertain();
            }
            return;
        }
        try {
            var result = new ObjectMapper().readTree(task.getResultPayloadJson());
            if (result == null
                    || result.has("error")
                    || "FAILED".equals(result.path("cleanupStatus").asText())
                    || "UNKNOWN".equals(result.path("resource").path("state").asText())
                    || "REQUIRES_INSPECTION"
                            .equals(result.path("resource").path("state").asText())) {
                var reservation =
                        em.find(
                                OperationReservation.class,
                                "task-" + task.getId(),
                                LockModeType.PESSIMISTIC_WRITE);
                if (reservation != null) reservation.markUncertain();
                return;
            }
        } catch (Exception invalid) {
            return;
        }
        finish(
                "task-" + task.getId(),
                verified,
                task.getTaskType() == OperationTaskType.MYSQL_RECOVERY_RESTORE);
    }

    private void finish(String command, boolean verified, boolean retain) {
        var reservation =
                em.find(OperationReservation.class, command, LockModeType.PESSIMISTIC_WRITE);
        if (reservation == null || !verified) return;
        if (retain) reservation.retain();
        else em.remove(reservation);
    }
}
