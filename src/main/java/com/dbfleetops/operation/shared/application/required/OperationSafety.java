package com.dbfleetops.operation.shared.application.required;

import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.job.domain.OperationJob;

/** 실행 직전 예약과 충돌 확인을 기존 Job/Task 흐름에 연결합니다. */
public interface OperationSafety {
    void captureTarget(OperationTask task);
    String admit(OperationTask task);
    String admitConfiguration(OperationJob job);
    void configurationFinished(Long jobId, boolean verified);
    void taskFinished(OperationTask task, boolean verified);
}
