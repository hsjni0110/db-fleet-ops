package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.TransitionService;
import com.dbfleetops.operation.job.application.execution.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.*;

import org.springframework.stereotype.Component;

@Component
public class TransitionExecution implements JobExecution, TaskSuccessHandler {
    private final TransitionService transitions;

    public TransitionExecution(TransitionService transitions) {
        this.transitions = transitions;
    }

    public boolean supports(JobType type) {
        return type == JobType.TRANSITION;
    }

    public boolean supports(OperationTaskType type) {
        return type == OperationTaskType.MYSQL_TRANSITION;
    }

    public JobExecutionOutcome execute(OperationJob job) {
        String blocked = transitions.start(job);
        return blocked == null
                ? JobExecutionOutcome.inProgress("안전 전환 검증 Task 배정")
                : JobExecutionOutcome.failed("TRANSITION_BLOCKED", blocked, false);
    }

    public void handleSuccess(OperationTask task, String result) {
        transitions.applyTaskResult(task, true);
    }
}
