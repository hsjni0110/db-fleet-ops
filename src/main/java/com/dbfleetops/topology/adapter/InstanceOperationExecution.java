package com.dbfleetops.topology.adapter;

import com.dbfleetops.operation.job.application.execution.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.topology.application.InstanceProvisioningService;

import org.springframework.stereotype.Component;

@Component
public class InstanceOperationExecution implements JobExecution, TaskSuccessHandler {
    private final InstanceProvisioningService service;

    public InstanceOperationExecution(InstanceProvisioningService service) {
        this.service = service;
    }

    /** 인스턴스 구축 및 볼륨 보존 정리 작업만 처리한다. */
    public boolean supports(JobType type) {
        return type == JobType.INSTANCE_PROVISION || type == JobType.INSTANCE_RETIRE;
    }

    /** 인스턴스 구축 및 정리 명령의 성공 보고만 처리한다. */
    public boolean supports(OperationTaskType type) {
        return type == OperationTaskType.MYSQL_INSTANCE_PROVISION
                || type == OperationTaskType.MYSQL_INSTANCE_RETIRE;
    }

    /** 실행 명령을 중복 생성하지 않고 비동기로 배정하며 아직 완료되지 않은 결과를 반환한다. */
    public JobExecutionOutcome execute(OperationJob job) {
        service.start(job);
        return JobExecutionOutcome.inProgress("인스턴스 작업 배정");
    }

    /** 성공 보고도 대상과 실행 결과를 다시 검증한 뒤 반영하며 실패하면 자원을 격리한다. */
    public void handleSuccess(OperationTask task, String result) {
        service.applyTaskResult(task, true);
    }
}
