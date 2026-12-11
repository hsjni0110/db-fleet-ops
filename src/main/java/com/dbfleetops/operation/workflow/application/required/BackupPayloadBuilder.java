package com.dbfleetops.operation.workflow.application.required;

/** Operation이 백업 Payload의 세부 형식을 모르고 다음 단계를 준비하도록 돕는 출구입니다. */
public interface BackupPayloadBuilder {
    /** 백업 요청에서 복원 검증을 선택했는지 확인합니다. */
    boolean shouldVerifyAfterBackup(String backupParametersJson);
    /** 원래 백업 요청과 성공 결과를 검증해 같은 백업 파일을 복원할 Task 입력을 만듭니다. */
    String createRestorePayload(Long jobId, Long backupTaskId, String parametersJson,
            String resultPayloadJson);
}
