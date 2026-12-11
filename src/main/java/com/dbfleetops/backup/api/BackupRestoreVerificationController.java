package com.dbfleetops.backup.api;

import com.dbfleetops.backup.application.BackupRestoreVerificationQueryService;
import com.dbfleetops.backup.dto.BackupRestoreVerificationResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BackupRestoreVerificationController {

    private final BackupRestoreVerificationQueryService queryService;

    public BackupRestoreVerificationController(BackupRestoreVerificationQueryService queryService) {
        this.queryService = queryService;
    }

    /** 백업 Job에 연결된 복원 검증 결과를 조회합니다. 복원을 새로 실행하지 않습니다. */
    @GetMapping("/api/v1/jobs/{jobId}/restore-verification")
    public BackupRestoreVerificationResponse getByOperationJobId(@PathVariable Long jobId) {
        return queryService.getByOperationJobId(jobId);
    }

    /** DB의 가장 최근 백업 복원 검증 결과를 조회합니다. */
    @GetMapping("/api/v1/databases/{databaseId}/restore-verifications/latest")
    public BackupRestoreVerificationResponse getLatestByDatabaseId(@PathVariable Long databaseId) {
        return queryService.getLatestByDatabaseId(databaseId);
    }

    /** 검증 ID에 해당하는 기술 검사와 업무 규칙 검사 결과를 조회합니다. */
    @GetMapping("/api/v1/restore-verifications/{verificationId}")
    public BackupRestoreVerificationResponse getById(@PathVariable Long verificationId) {
        return queryService.getById(verificationId);
    }
}
