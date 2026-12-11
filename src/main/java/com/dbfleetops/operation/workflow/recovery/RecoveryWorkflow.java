package com.dbfleetops.operation.workflow.recovery;

import com.dbfleetops.operation.job.application.execution.JobExecution;
import com.dbfleetops.operation.job.application.execution.JobExecutionOutcome;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.workflow.application.provided.RecoveryTaskResults;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

@Component
public class RecoveryWorkflow implements JobExecution, RecoveryTaskResults {
    private final JobStore jobs;
    private final TaskStore tasks;
    private final RecoveryCommands recovery;
    private final Clock clock;
    private final com.dbfleetops.operation.shared.application.required.CredentialReader credentials;

    public RecoveryWorkflow(
            JobStore jobs,
            TaskStore tasks,
            RecoveryCommands recovery,
            Clock clock,
            com.dbfleetops.operation.shared.application.required.CredentialReader credentials) {
        this.jobs = jobs;
        this.tasks = tasks;
        this.recovery = recovery;
        this.clock = clock;
        this.credentials = credentials;
    }

    /** 복구 종류의 Job만 처리합니다. */
    public boolean supports(JobType type) {
        return type == JobType.RECOVERY;
    }

    /** Job 잠금을 잡고 첫 Task를 한 번만 배정하며 Job은 실행 중 상태로 둡니다. */
    @Transactional
    public JobExecutionOutcome execute(OperationJob job) {
        jobs.findByIdForUpdate(job.getId()).orElseThrow();
        if (tasks.findByJob(job.getId()).isEmpty())
            enqueue(job.getId(), recovery.start(job.getId()));
        return JobExecutionOutcome.inProgress("복구 Agent Task 배정");
    }

    /** Job 잠금으로 결과 처리를 직렬화하고 다음 작업을 배정하거나 최종 결과를 기록합니다. */
    @Transactional
    public void continueAfterSuccess(Long taskId, String resultJson) {
        var task = tasks.findById(taskId).orElseThrow();
        var job = jobs.findByIdForUpdate(task.getOperationJobId()).orElseThrow();
        if (job.getStatus() != JobStatus.RUNNING) return;
        var outcome =
                recovery.complete(
                        job.getId(),
                        RecoveryAction.fromTaskType(task.getTaskType()).wireName(),
                        resultJson);
        if (outcome.next() != null) enqueue(job.getId(), outcome.next());
        else if (outcome.passed()) job.succeed(LocalDateTime.now(clock), outcome.summary());
        else job.fail(LocalDateTime.now(clock), "RECOVERY_FAILED", outcome.summary());
    }

    private void enqueue(Long jobId, RecoveryCommands.Command command) {
        var type = RecoveryAction.fromWireName(command.action()).taskType();
        if (!tasks.existsByJobAndType(jobId, type))
            tasks.save(
                    OperationTask.createForJob(
                            command.agentId(),
                            jobId,
                            credentials
                                    .findCredentialByDatabase(
                                            jobs.findByIdForUpdate(jobId)
                                                    .orElseThrow()
                                                    .getTargetDatabaseId())
                                    .orElseThrow()
                                    .id(),
                            type,
                            command.parametersJson()));
    }
}
