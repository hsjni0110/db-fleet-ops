package com.dbfleetops.replication.adapter;

import com.dbfleetops.operation.job.application.execution.JobExecution;
import com.dbfleetops.operation.job.application.execution.JobExecutionOutcome;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.replication.application.ReplicaOperationService;

import org.springframework.stereotype.Component;

@Component
public class ReplicaOperationExecution implements JobExecution, TaskSuccessHandler {
    private final ReplicaOperationService replicas;

    public ReplicaOperationExecution(ReplicaOperationService replicas) {
        this.replicas = replicas;
    }

    public boolean supports(JobType type) {
        return type == JobType.REPLICA_CREATE || type == JobType.REPLICA_RETIRE;
    }

    public boolean supports(OperationTaskType type) {
        return type == OperationTaskType.MYSQL_REPLICA_CREATE
                || type == OperationTaskType.MYSQL_REPLICA_RETIRE;
    }

    public JobExecutionOutcome execute(OperationJob job) {
        replicas.start(job);
        return JobExecutionOutcome.inProgress("Replica 작업 배정");
    }

    public void handleSuccess(OperationTask task, String result) {
        replicas.result(task, true);
    }
}
