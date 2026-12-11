package com.dbfleetops.operation.job.adapter.webapi;

import com.dbfleetops.operation.job.application.provided.JobOperations;
import com.dbfleetops.operation.job.dto.CreateConfigurationApplyJobRequest;
import com.dbfleetops.operation.job.dto.OperationJobResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/operations/configuration-applies")
public class ConfigurationApplyOperationController {

    private final JobOperations operationJobService;

    public ConfigurationApplyOperationController(JobOperations operationJobService) {
        this.operationJobService = operationJobService;
    }

    /** 요청 값을 검증한 뒤 설정 변경 Job을 등록합니다. 실제 적용은 Worker가 수행합니다. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OperationJobResponse createConfigurationApplyJob(@PathVariable Long databaseId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateConfigurationApplyJobRequest request) {
        return operationJobService.createConfigurationApplyJob(databaseId, idempotencyKey, request);
    }
}
