package com.dbfleetops.operation.job.adapter.webapi;

import com.dbfleetops.operation.job.application.provided.JobOperations;
import com.dbfleetops.operation.job.dto.CreateBackupJobRequest;
import com.dbfleetops.operation.job.dto.OperationJobResponse;
import com.dbfleetops.operation.job.dto.BackupBinlogPosition;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
public class OperationJobController {

    private final JobOperations operationJobService;

    public OperationJobController(
            JobOperations operationJobService
    ) {
        this.operationJobService = operationJobService;
    }

    /** 백업 Job을 대기열에 등록합니다. 같은 중복 방지 키의 요청은 기존 Job을 반환하며 백업 완료를 기다리지 않습니다. */
    @PostMapping("/api/v1/database-instances/{databaseId}/operations/backups")
    public ResponseEntity<OperationJobResponse> createBackupJob(
            @PathVariable Long databaseId,
            @RequestHeader(
                    value = "Idempotency-Key",
                    required = false
            ) String idempotencyKey,
            @RequestBody CreateBackupJobRequest request
    ) {
        OperationJobResponse response =
                operationJobService.createBackupJob(
                        databaseId,
                        idempotencyKey,
                        request
                );

        return ResponseEntity
                .status(HttpStatus.ACCEPTED)
                .body(response);
    }

    /** Job의 현재 저장 상태와 결과를 조회합니다. */
    @GetMapping("/api/v1/jobs/{jobId}")
    public ResponseEntity<OperationJobResponse> getJob(
            @PathVariable Long jobId
    ) {
        return ResponseEntity.ok(
                operationJobService.getJob(jobId)
        );
    }

    /** 전체 Job 목록을 최근 생성 순서로 조회합니다. */
    @GetMapping("/api/v1/jobs")
    public ResponseEntity<List<OperationJobResponse>> getJobs() {
        return ResponseEntity.ok(operationJobService.getJobs());
    }

    /** 백업에 기록된 binlog 시작 위치를 조회하며, 기록이 없으면 HTTP 204를 반환합니다. */
    @GetMapping("/api/v1/jobs/{jobId}/backup-binlog-position")
    public ResponseEntity<BackupBinlogPosition> getBackupBinlogPosition(@PathVariable Long jobId) {
        return operationJobService.getBackupBinlogPosition(jobId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }
}
