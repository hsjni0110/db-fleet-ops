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
    public OperationSafetyController(EntityManager em) {this.em=em;}
    public record TaskView(Long taskId,String status,boolean cancellationRequested,String reason,boolean reservationHeld) {}
    @GetMapping @Transactional(readOnly=true)
    public List<TaskView> view(@PathVariable Long jobId) {
        return tasks(jobId,false).stream().map(t->new TaskView(t.getId(),t.getStatus().name(),t.isCancellationRequested(),
                t.getErrorMessage(),em.find(OperationReservation.class,"task-"+t.getId())!=null)).toList();
    }
    @PostMapping("/cancel") @Transactional
    public List<TaskView> cancel(@PathVariable Long jobId) {
        for(var task:tasks(jobId,true)) {
            if(task.getStatus()==OperationTaskStatus.RUNNING || task.getStatus()==OperationTaskStatus.QUEUED)
                task.requestCancellation(LocalDateTime.now());
        }
        return view(jobId);
    }
    private List<OperationTask> tasks(Long id,boolean lock) {
        var query=em.createQuery("select t from OperationTask t where t.operationJobId=:job order by t.id",OperationTask.class).setParameter("job",id);
        if(lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultList();
    }
}
