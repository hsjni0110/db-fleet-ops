package com.dbfleetops.operation.job.application.execution;

import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;

/** 선점한 Job 한 종류의 실행을 시작합니다. */
public interface JobExecution {

    /** 이 실행기가 처리하는 Job 종류인지 확인합니다. */
    boolean supports(JobType jobType);

    /** 선점된 Job의 실행을 시작하고 완료·실패 또는 후속 Task 대기 상태를 반환합니다. */
    JobExecutionOutcome execute(OperationJob job);
}
