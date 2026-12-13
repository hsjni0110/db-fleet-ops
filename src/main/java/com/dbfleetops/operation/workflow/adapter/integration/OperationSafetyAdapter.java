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
    private final OperationGuard guard = new OperationGuard();
    public OperationSafetyAdapter(EntityManager em, TopologyService topology) { this.em=em; this.topology=topology; }

    public String admit(OperationTask task) {
        if (task.getTaskType() == OperationTaskType.COLLECT_LINUX_STATUS) return null;
        if (task.getOperationJobId() == null) return "Job에 연결되지 않은 DB 변경 명령입니다.";
        var job=em.find(OperationJob.class,task.getOperationJobId());
        if (job==null) return "Job을 찾을 수 없습니다.";
        Kind kind=switch(task.getTaskType()) {
            case MYSQL_LOGICAL_BACKUP -> Kind.BACKUP;
            case MYSQL_RECOVERY_RESTORE -> Kind.RESTORE;
            case MYSQL_RECOVERY_REPLAY -> Kind.RESTORE;
            default -> Kind.DIAGNOSE;
        };
        Resources request=task.getTaskType()==OperationTaskType.MYSQL_RECOVERY_RESTORE
                ? new Resources(1,1073741824L,10737418240L) : Resources.NONE;
        String blocked=admit("task-"+task.getId(),job,task.getAgentId(),kind,request,task.getCreatedAt());
        if(blocked==null && kind==Kind.BACKUP) {
            var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId());
            var instance=em.find(com.dbfleetops.topology.domain.DatabaseInstance.class,db.getInstanceId());
            try {
                var json=new com.fasterxml.jackson.databind.ObjectMapper();
                var parameters=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(task.getParametersJson());
                parameters.put("expectedServerUuid",instance.getServerUuid());
                task.bindParameters(json.writeValueAsString(parameters));
            } catch(Exception invalid) { throw new IllegalStateException("백업 출처 고정 실패",invalid); }
        }
        return blocked;
    }
    public String admitConfiguration(OperationJob job) {
        var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId());
        return admit("job-"+job.getId(),job,db==null?null:db.getAssignedAgentId(),Kind.CONFIGURE,Resources.NONE,job.getCreatedAt());
    }
    private String admit(String command, OperationJob job, Long agentId, Kind kind, Resources request,
                         java.time.LocalDateTime createdAt) {
        var db=em.find(ManagedDatabase.class,job.getTargetDatabaseId(),LockModeType.PESSIMISTIC_WRITE);
        if (db==null || agentId==null || !agentId.equals(db.getAssignedAgentId())) return "DB 호스트 배정이 변경되었습니다.";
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
        String target=db.getInstanceId()==null ? "database-"+db.getId() : db.getInstanceId();
        var reservations=em.createQuery("select r from OperationReservation r where r.hostId=:host",OperationReservation.class)
                .setParameter("host",host.getId()).getResultList();
        var active=reservations.stream().filter(r->r.getTargetId().equals(target) && !r.isRetained()).map(OperationReservation::getKind).toList();
        var reserved=new Resources(reservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                reservations.stream().mapToLong(OperationReservation::getMemoryBytes).reduce(0,Math::addExact),
                reservations.stream().mapToLong(OperationReservation::getStorageBytes).reduce(0,Math::addExact));
        var budget=new Resources(host.getCpuBudget(),host.getMemoryBudgetBytes(),host.getStorageBudgetBytes());
        var decision=guard.evaluate(new OperationIntent(kind,host.getId(),target,version,command,request),
                new ResourceSnapshot(false,host.getId(),version,fresh,active,budget,reserved));
        if(!decision.allowed()) return decision.reason();
        em.persist(new OperationReservation(command,host.getId(),target,kind,request));
        return null;
    }
    public void configurationFinished(Long id, boolean verified) { finish("job-"+id,verified,false); }
    public void taskFinished(OperationTask task, boolean verified) {
        try {
            var result=new com.fasterxml.jackson.databind.ObjectMapper().readTree(task.getResultPayloadJson());
            if(result==null || result.has("error") || "REQUIRES_INSPECTION".equals(result.path("resource").path("state").asText())) return;
        } catch(Exception invalid) { return; }
        finish("task-"+task.getId(),verified,task.getTaskType()==OperationTaskType.MYSQL_RECOVERY_RESTORE);
    }
    private void finish(String command, boolean verified, boolean retain) {
        var reservation=em.find(OperationReservation.class,command,LockModeType.PESSIMISTIC_WRITE);
        if(reservation==null || !verified) return;
        if(retain) reservation.retain(); else em.remove(reservation);
    }
}
