package com.dbfleetops.backup.adapter;

import com.dbfleetops.backup.application.ArtifactRetentionService;
import com.dbfleetops.operation.job.application.execution.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.*;

import org.springframework.stereotype.Component;

@Component
public class ArtifactRetirementExecution implements JobExecution, TaskSuccessHandler {
    private final ArtifactRetentionService service;

    public ArtifactRetirementExecution(ArtifactRetentionService service) {
        this.service = service;
    }

    public boolean supports(JobType type) {
        return type == JobType.ARTIFACT_RETIRE;
    }

    public boolean supports(OperationTaskType type) {
        return type == OperationTaskType.MYSQL_ARTIFACT_DELETE;
    }

    public JobExecutionOutcome execute(OperationJob job) {
        service.start(job);
        return JobExecutionOutcome.inProgress("만료 자료 정리 배정");
    }

    public void handleSuccess(OperationTask task, String result) {
        service.result(task, result);
    }
}
