package com.dbfleetops.operation.workflow.adapter.integration;

import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskStatus;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/safety")
public class OperationSafetyController {
    private final EntityManager em;
    private final com.dbfleetops.backup.application.ArtifactRetentionService retention;
    private final com.dbfleetops.topology.application.InstanceProvisioningService provisioning;
    public OperationSafetyController(EntityManager em,com.dbfleetops.topology.application.InstanceProvisioningService provisioning,com.dbfleetops.backup.application.ArtifactRetentionService retention) {this.retention=retention;this.em=em;this.provisioning=provisioning;}
    public record TaskView(Long taskId,String status,boolean cancellationRequested,String reason,String errorCode,boolean reservationHeld) {}
    @GetMapping @Transactional(readOnly=true)
    public List<TaskView> view(@PathVariable Long jobId) {
        return tasks(jobId,false).stream().map(t->new TaskView(t.getId(),t.getStatus().name(),t.isCancellationRequested(),
                t.getErrorMessage(),t.getErrorCode(),em.find(OperationReservation.class,"task-"+t.getId())!=null)).toList();
    }
    @PostMapping("/cancel") @Transactional
    public List<TaskView> cancel(@PathVariable Long jobId) {
        var current=tasks(jobId,true);
        var job=em.find(com.dbfleetops.operation.job.domain.OperationJob.class,jobId,LockModeType.PESSIMISTIC_WRITE);
        if(job==null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"Job이 없습니다.");
        if(job.getStatus()!=com.dbfleetops.operation.job.domain.JobStatus.RUNNING && job.getStatus()!=com.dbfleetops.operation.job.domain.JobStatus.QUEUED) return view(jobId);
        if(current.isEmpty() && job.getStatus()==com.dbfleetops.operation.job.domain.JobStatus.RUNNING)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"단계 시작 중입니다. Task 배정 후 취소 요청하세요.");
        job.requestCancellation();
        boolean active=current.stream().anyMatch(t->t.getStatus()==OperationTaskStatus.RUNNING || t.getStatus()==OperationTaskStatus.RECONCILING);
        for(var task:current) {
            if(task.getStatus()==OperationTaskStatus.RUNNING || task.getStatus()==OperationTaskStatus.QUEUED)
                task.requestCancellation(LocalDateTime.now());
        }
        if(!active) {job.cancel(LocalDateTime.now());provisioning.cancelBeforeExecution(job,current);retention.cancelBeforeExecution(job,current); }
        return view(jobId);
    }
    private List<OperationTask> tasks(Long id,boolean lock) {
        var query=em.createQuery("select t from OperationTask t where t.operationJobId=:job order by t.id",OperationTask.class).setParameter("job",id);
        if(lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultList();
    }
}
