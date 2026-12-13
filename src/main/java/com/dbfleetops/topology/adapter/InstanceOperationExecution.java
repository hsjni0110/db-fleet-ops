package com.dbfleetops.topology.adapter;

import com.dbfleetops.topology.application.InstanceProvisioningService;
import com.dbfleetops.operation.job.application.execution.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.*;
import org.springframework.stereotype.Component;

@Component
public class InstanceOperationExecution implements JobExecution,TaskSuccessHandler {
    private final InstanceProvisioningService service;
    public InstanceOperationExecution(InstanceProvisioningService service) {this.service=service;}
    public boolean supports(JobType type) {return type==JobType.INSTANCE_PROVISION||type==JobType.INSTANCE_RETIRE;}
    public boolean supports(OperationTaskType type) {return type==OperationTaskType.MYSQL_INSTANCE_PROVISION||type==OperationTaskType.MYSQL_INSTANCE_RETIRE;}
    public JobExecutionOutcome execute(OperationJob job) {service.start(job);return JobExecutionOutcome.inProgress("인스턴스 작업 배정");}
    public void handleSuccess(OperationTask task,String result) {service.result(task,true);}
}
