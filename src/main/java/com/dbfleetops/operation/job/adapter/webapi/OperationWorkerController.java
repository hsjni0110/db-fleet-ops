package com.dbfleetops.operation.job.adapter.webapi;

import com.dbfleetops.operation.job.application.provided.JobAcquisition;
import com.dbfleetops.operation.job.application.provided.JobReports;
import com.dbfleetops.operation.job.dto.JobAcquisitionResponse;
import com.dbfleetops.operation.job.dto.FailJobRequest;
import com.dbfleetops.operation.job.dto.OperationJobResponse;
import com.dbfleetops.operation.job.dto.SucceedJobRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/workers/{workerId}/jobs")
public class OperationWorkerController {

    private final JobAcquisition jobAcquisition;
    private final JobReports jobReports;

    public OperationWorkerController(JobAcquisition jobAcquisition, JobReports jobReports) {
        this.jobAcquisition = jobAcquisition;
        this.jobReports = jobReports;
    }

    /** 실행 가능한 Job 하나를 선점하고 작업 종류에 맞는 실행을 시작합니다. 없으면 미선점 응답을 반환합니다. */
    @PostMapping("/acquire")
    public ResponseEntity<JobAcquisitionResponse> acquireJob(
            @PathVariable String workerId
    ) {
        return ResponseEntity.ok(
                jobAcquisition.acquireJob(workerId)
        );
    }
    
    /** Worker의 Job 실행권을 확인하고 직접 수행한 작업의 성공 결과를 반영합니다. */
    @PostMapping("/{jobId}/succeed")
    public ResponseEntity<OperationJobResponse> succeedJob(
            @PathVariable String workerId,
            @PathVariable Long jobId,
            @RequestBody SucceedJobRequest request
    ) {
        return ResponseEntity.ok(
                jobReports.succeedJob(
                        workerId,
                        jobId,
                        request
                )
        );
    }

    /** Worker의 Job 실행권을 확인하고 실패 결과 및 재시도 정책을 반영합니다. */
    @PostMapping("/{jobId}/fail")
    public ResponseEntity<OperationJobResponse> failJob(
            @PathVariable String workerId,
            @PathVariable Long jobId,
            @RequestBody FailJobRequest request
    ) {
        return ResponseEntity.ok(
                jobReports.failJob(
                        workerId,
                        jobId,
                        request
                )
        );
    }
}
