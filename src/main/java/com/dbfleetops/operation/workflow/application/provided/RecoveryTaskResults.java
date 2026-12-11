package com.dbfleetops.operation.workflow.application.provided;

public interface RecoveryTaskResults {
    /** Agent Task의 성공 결과를 반영해 실행 중인 복구 Job을 이어서 진행하거나 종료합니다. 이미 종료된 Job은 처리하지 않습니다. */
    void continueAfterSuccess(Long taskId, String resultJson);
}
