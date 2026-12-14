package com.dbfleetops.operation.workflow.adapter.integration;

import com.dbfleetops.operation.shared.application.required.OperationSafety;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.topology.domain.ManagedHost;
import com.dbfleetops.topology.domain.InstanceObservation;
import com.dbfleetops.topology.application.TopologyService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

@Component
@Transactional
public class OperationSafetyAdapter implements OperationSafety {
    private final EntityManager em;
    private final TopologyService topology;
    private final com.dbfleetops.topology.application.InstanceProvisioningService provisioning;
    private final com.dbfleetops.backup.application.ArtifactRetentionService retention;
    private final OperationGuard guard = new OperationGuard();
    public OperationSafetyAdapter(EntityManager em, TopologyService topology, com.dbfleetops.topology.application.InstanceProvisioningService provisioning,com.dbfleetops.backup.application.ArtifactRetentionService retention) { this.retention=retention; this.em=em; this.topology=topology; this.provisioning=provisioning; }

    public void captureTarget(OperationTask task) {
        if(task.getTaskType()==OperationTaskType.COLLECT_LINUX_STATUS || task.getOperationJobId()==null) return;
        var job=em.find(OperationJob.class,task.getOperationJobId());
        if(job==null) return;
        var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId(),LockModeType.PESSIMISTIC_WRITE);
        if(db!=null) task.captureTarget(topology.targetVersion(db),db.getInstanceId());
    }

    public String admit(OperationTask task) {
        if (task.getTaskType() == OperationTaskType.COLLECT_LINUX_STATUS) return null;
        if (task.getOperationJobId() == null) return "Job에 연결되지 않은 DB 변경 명령입니다.";
        var job=em.find(OperationJob.class,task.getOperationJobId());
        if (job==null || job.isCancellationRequested() || job.getStatus()!=com.dbfleetops.operation.job.domain.JobStatus.RUNNING)
            return "실행 중인 Job에 연결된 명령만 허용합니다.";
        var type=task.getTaskType();
        if(type==OperationTaskType.MYSQL_ARTIFACT_DELETE) return retention.admit(task,job);
        if(type==OperationTaskType.MYSQL_INSTANCE_PROVISION || type==OperationTaskType.MYSQL_INSTANCE_RETIRE) return provisioning.admit(task,job);
        boolean backup=type==OperationTaskType.MYSQL_LOGICAL_BACKUP || type==OperationTaskType.MYSQL_RESTORE_VERIFY;
        if(backup != (job.getJobType()==com.dbfleetops.operation.job.domain.JobType.BACKUP)
                || (!backup && job.getJobType()!=com.dbfleetops.operation.job.domain.JobType.RECOVERY))
            return "Job과 Task 종류가 다릅니다.";
        com.fasterxml.jackson.databind.node.ObjectNode parameters;
        try {
            var node=new com.fasterxml.jackson.databind.ObjectMapper().readTree(task.getParametersJson());
            if(!(node instanceof com.fasterxml.jackson.databind.node.ObjectNode object)) return "Task 입력은 JSON 객체여야 합니다.";
            parameters=object;
        } catch(Exception invalid) { return "Task JSON 형식이 올바르지 않습니다."; }
        boolean archivedPreparation=(type==OperationTaskType.MYSQL_RECOVERY_PLAN || type==OperationTaskType.MYSQL_RECOVERY_CATALOG) && parameters.path("archiveId").asText().matches("archive-[0-9]+");
        boolean isolated=(type==OperationTaskType.MYSQL_RESTORE_VERIFY && parameters.path("isolated").asBoolean()) || type==OperationTaskType.MYSQL_RECOVERY_RESTORE || type==OperationTaskType.MYSQL_RECOVERY_REPLAY
                || type==OperationTaskType.MYSQL_RECOVERY_VERIFY;
        if(isolated && parameters.path("candidateId").asText().isBlank()) return "복구 대상 식별자가 없습니다.";
        var boundDatabase=em.find(ManagedDatabase.class,job.getTargetDatabaseId(),LockModeType.PESSIMISTIC_WRITE);
        if(boundDatabase==null) return "DB 대상이 없습니다.";
        if(boundDatabase.getStatus()!=com.dbfleetops.database.domain.DatabaseStatus.ACTIVE) return "사용 가능하거나 활성 상태인 DB가 아닙니다.";
        if(!topology.targetVersion(boundDatabase).equals(task.getExpectedTopologyVersion())
                || !java.util.Objects.equals(boundDatabase.getInstanceId(),task.getExpectedInstanceId()))
            return "명령 생성 이후 topology 버전 또는 물리 인스턴스가 변경되었습니다.";
        if(!isolated && (!parameters.path("host").asText().equals(boundDatabase.getHost())
                || parameters.path("port").asInt()!=boundDatabase.getPort()
                || parameters.path("databaseId").asLong()!=job.getTargetDatabaseId()))
            return "명령의 실제 연결 대상이 Job 대상과 다릅니다.";
        if(backup && !parameters.path(type==OperationTaskType.MYSQL_LOGICAL_BACKUP?"databaseName":"sourceDatabaseName").asText().equals(boundDatabase.getDatabaseName()))
            return "명령의 스키마가 Job 대상과 다릅니다.";
        Kind kind=switch(type) {
            case MYSQL_LOGICAL_BACKUP -> Kind.BACKUP;
            case MYSQL_RESTORE_VERIFY, MYSQL_RECOVERY_RESTORE, MYSQL_RECOVERY_REPLAY -> Kind.RESTORE;
            default -> Kind.DIAGNOSE;
        };
        Resources request=(type==OperationTaskType.MYSQL_RECOVERY_RESTORE || (type==OperationTaskType.MYSQL_RESTORE_VERIFY && isolated))
                ? new Resources(1,1073741824L,10737418240L) : Resources.NONE;
        String blocked=admit("task-"+task.getId(),job,task.getAgentId(),kind,request,task.getCreatedAt(),isolated?parameters.path("candidateId").asText():archivedPreparation?"artifact-"+parameters.path("backup").path("artifactId").asLong():null);
        if(blocked==null && backup) {
            var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId());
            var instance=db.getInstanceId()==null?null:em.find(com.dbfleetops.topology.domain.DatabaseInstance.class,db.getInstanceId());
            if(instance==null) throw new IllegalStateException("관측된 백업 출처가 없습니다.");
            parameters.put("expectedServerUuid",instance.getServerUuid());
            task.bindParameters(parameters.toString());
        }
        return blocked;
    }
    public String admitConfiguration(OperationJob job) {
        var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId(),LockModeType.PESSIMISTIC_WRITE);
        if(db==null || !topology.targetVersion(db).equals(job.getExpectedTopologyVersion())
                || !java.util.Objects.equals(db.getInstanceId(),job.getExpectedInstanceId()))
            return "설정 명령 생성 이후 topology 또는 물리 인스턴스가 변경되었습니다.";
        return admit("job-"+job.getId(),job,db==null?null:db.getAssignedAgentId(),Kind.CONFIGURE,Resources.NONE,job.getCreatedAt(),null);
    }
    private String admit(String command, OperationJob job, Long agentId, Kind kind, Resources request,
                         java.time.LocalDateTime createdAt, String isolatedTarget) {
        var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId(),LockModeType.PESSIMISTIC_WRITE);
        if(db!=null && db.getStatus()!=com.dbfleetops.database.domain.DatabaseStatus.ACTIVE) return "비활성 DB 작업은 차단합니다.";
        if (db==null || agentId==null || !agentId.equals(db.getAssignedAgentId())) return "DB 호스트 배정이 변경되었습니다.";
        if(db.getInstanceId()!=null && isolatedTarget==null)
            em.find(com.dbfleetops.topology.domain.DatabaseInstance.class,db.getInstanceId(),LockModeType.PESSIMISTIC_WRITE);
        var hosts=em.createQuery("select h from ManagedHost h where h.agentId=:agent",ManagedHost.class)
                .setParameter("agent",agentId).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        if(hosts.isEmpty()) return "호스트 등록이 필요합니다.";
        var host=hosts.getFirst();
        if (db.getUpdatedAt()!=null && db.getUpdatedAt().isAfter(createdAt)) return "명령 생성 후 DB 연결 정보가 변경되었습니다.";
        var existing=em.find(OperationReservation.class,command);
        if(existing!=null) return "이전 실행 기록 확인이 필요합니다.";
        var observation=em.find(InstanceObservation.class,db.getId());
        String version=topology.targetVersion(db);
        boolean fresh=observation!=null && observation.getObservedAt().isAfter(Instant.now().minusSeconds(15))
                && "UP".equals(observation.getStatus()) && version.equals(observation.getTargetVersion())
                && host.getId().equals(observation.getObserverHostId());
        String target=isolatedTarget!=null?isolatedTarget:(db.getInstanceId()==null ? "database-"+db.getId() : db.getInstanceId());
        if(isolatedTarget!=null) fresh=true;
        var reservations=em.createQuery("select r from OperationReservation r where r.hostId=:host or r.targetId=:target",OperationReservation.class)
                .setParameter("host",host.getId()).setParameter("target",target)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        var active=reservations.stream().filter(r->r.getTargetId().equals(target) && !r.isRetained()).map(r->r.isUncertain()?Kind.UNKNOWN:r.getKind()).toList();
        var hostReservations=reservations.stream().filter(r->r.getHostId().equals(host.getId())).toList();
        var reserved=new Resources(hostReservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                hostReservations.stream().mapToLong(OperationReservation::getMemoryBytes).reduce(0,Math::addExact),
                hostReservations.stream().mapToLong(OperationReservation::getStorageBytes).reduce(0,Math::addExact));
        var budget=new Resources(host.getCpuBudget(),host.getMemoryBudgetBytes(),host.getStorageBudgetBytes());
        var decision=guard.evaluate(new OperationIntent(kind,host.getId(),target,version,command,request),
                new ResourceSnapshot(false,host.getId(),version,fresh,active,budget,reserved));
        if(!decision.allowed()) return decision.reason();
        em.persist(new OperationReservation(command,host.getId(),target,kind,request));
        return null;
    }
    public void configurationFinished(Long id, boolean verified) { finish("job-"+id,verified,false); }
    public void taskFinished(OperationTask task, boolean verified) {
        if(task.getTaskType()==OperationTaskType.MYSQL_INSTANCE_PROVISION || task.getTaskType()==OperationTaskType.MYSQL_INSTANCE_RETIRE) {
            var job=em.find(OperationJob.class,task.getOperationJobId());
            if(!verified || task.isCancellationRequested() || (job!=null&&job.isCancellationRequested())) provisioning.result(task,verified);
            return;
        }
        if(!verified) {
            if("TASK_EXECUTION_REJECTED".equals(task.getErrorCode())) finish("task-"+task.getId(),true,false);
            else {
                var reservation=em.find(OperationReservation.class,"task-"+task.getId(),LockModeType.PESSIMISTIC_WRITE);
                if(reservation!=null) reservation.markUncertain();
            }
            return;
        }
        try {
            var result=new com.fasterxml.jackson.databind.ObjectMapper().readTree(task.getResultPayloadJson());
            if(result==null || result.has("error") || "FAILED".equals(result.path("cleanupStatus").asText())
                    || "UNKNOWN".equals(result.path("resource").path("state").asText())
                    || "REQUIRES_INSPECTION".equals(result.path("resource").path("state").asText())) {
                var reservation=em.find(OperationReservation.class,"task-"+task.getId(),LockModeType.PESSIMISTIC_WRITE);
                if(reservation!=null) reservation.markUncertain();
                return;
            }
        } catch(Exception invalid) { return; }
        finish("task-"+task.getId(),verified,task.getTaskType()==OperationTaskType.MYSQL_RECOVERY_RESTORE);
    }
    private void finish(String command, boolean verified, boolean retain) {
        var reservation=em.find(OperationReservation.class,command,LockModeType.PESSIMISTIC_WRITE);
        if(reservation==null || !verified) return;
        if(retain) reservation.retain(); else em.remove(reservation);
    }
}
