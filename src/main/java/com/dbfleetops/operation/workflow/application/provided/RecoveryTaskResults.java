package com.dbfleetops.operation.workflow.application.provided;
public interface RecoveryTaskResults {
    void continueAfterSuccess(Long taskId, String resultJson);
}
