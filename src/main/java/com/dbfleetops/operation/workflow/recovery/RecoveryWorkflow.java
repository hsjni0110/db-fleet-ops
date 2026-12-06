package com.dbfleetops.operation.workflow.recovery;

import com.dbfleetops.operation.job.application.execution.*;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands;
import com.dbfleetops.operation.workflow.application.provided.RecoveryTaskResults;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;

@Component
public class RecoveryWorkflow implements JobExecution, RecoveryTaskResults {
    private final JobStore jobs;
    private final TaskStore tasks;
    private final RecoveryCommands recovery;
    private final Clock clock;
    private final com.dbfleetops.operation.shared.application.required.CredentialReader credentials;
    public RecoveryWorkflow(JobStore jobs, TaskStore tasks, RecoveryCommands recovery, Clock clock, com.dbfleetops.operation.shared.application.required.CredentialReader credentials) {
        this.jobs=jobs; this.tasks=tasks; this.recovery=recovery; this.clock=clock;this.credentials=credentials;
    }
    public boolean supports(JobType type) { return type==JobType.RECOVERY; }
    @Transactional
    public JobExecutionOutcome execute(OperationJob job) {
        jobs.findByIdForUpdate(job.getId()).orElseThrow();
        if(tasks.findByJob(job.getId()).isEmpty()) enqueue(job.getId(), recovery.start(job.getId()));
        return JobExecutionOutcome.inProgress("복구 Agent Task 배정");
    }
    @Transactional
    public void continueAfterSuccess(Long taskId, String resultJson) {
        var task=tasks.findById(taskId).orElseThrow();
        var job=jobs.findByIdForUpdate(task.getOperationJobId()).orElseThrow();
        if(job.getStatus()!=JobStatus.RUNNING) return;
        var outcome=recovery.complete(job.getId(), task.getTaskType().name().substring("MYSQL_RECOVERY_".length()).toLowerCase(java.util.Locale.ROOT), resultJson);
        if(outcome.next()!=null) enqueue(job.getId(),outcome.next());
        else if(outcome.passed()) job.succeed(LocalDateTime.now(clock),outcome.summary());
        else job.fail(LocalDateTime.now(clock),"RECOVERY_FAILED",outcome.summary());
    }
    private void enqueue(Long jobId, RecoveryCommands.Command command) {
        var type=OperationTaskType.valueOf("MYSQL_RECOVERY_"+command.action().toUpperCase(java.util.Locale.ROOT));
        if(!tasks.existsByJobAndType(jobId,type))
            tasks.save(OperationTask.createForJob(command.agentId(),jobId,
                    credentials.findCredentialByDatabase(jobs.findByIdForUpdate(jobId).orElseThrow().getTargetDatabaseId()).orElseThrow().id(),
                    type,command.parametersJson()));
    }
}
