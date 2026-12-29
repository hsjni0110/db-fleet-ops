package com.dbfleetops.workload;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.*;
import com.dbfleetops.workload.domain.WorkloadRun;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

class WorkloadRunTest {
    @Test
    void missingTerminationNeverMeansSuccessAndExpiryPreservesEvidence() {
        Instant now = Instant.now();
        var run =
                new WorkloadRun(
                        "run",
                        "cluster",
                        "host",
                        1L,
                        "credential",
                        1L,
                        WorkloadRun.Kind.RUN,
                        "{}",
                        "preview",
                        now,
                        now.plusSeconds(10));
        run.report(1, "SUCCEEDED", "{\"committed\":9}", "응답 유실", false, now);
        assertThat(run.getState()).isEqualTo("REQUIRES_INSPECTION");
        run.expire(now.plusSeconds(30));
        assertThat(run.isStopRequested()).isTrue();
        assertThat(run.getResultJson()).contains("9");
        assertThat(run.isRuntimeStopped()).isFalse();
        run.report(2, "REQUIRES_INSPECTION", "{}", "최종 결과 없음", true, now.plusSeconds(40));
        assertThat(run.getResultJson()).contains("9");
        assertThat(run.isRuntimeStopped()).isTrue();
    }

    @Test
    void confirmedLateResultUpdatesTimedOutHistoryWithoutRequeue() {
        var now = LocalDateTime.now();
        var job =
                OperationJob.createNonRetryable(
                        JobType.WORKLOAD, 1L, "operator", "request", "{}", now);
        job.start("agent", now, now.plusSeconds(1));
        job.timeout(now.plusSeconds(2));
        job.reconcileNonRetryableResult(
                JobStatus.SUCCEEDED, now.plusSeconds(3), "WORKLOAD_SUCCEEDED", "종료 확인");
        assertThat(job.getStatus()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(job.hasRemainingRetries()).isFalse();
    }

    @Test
    void loadDoesNotBlockFailoverButPreventsRetirement() {
        var guard = new OperationGuard();
        var snapshot =
                new OperationGuard.ResourceSnapshot(
                        true,
                        "host",
                        "v1",
                        true,
                        List.of(OperationKind.WORKLOAD),
                        ResourceRequirements.NONE,
                        ResourceRequirements.NONE);
        assertThat(
                        guard.evaluate(
                                        new OperationGuard.OperationIntent(
                                                OperationKind.TRANSITION,
                                                "host",
                                                "db",
                                                "v1",
                                                "request",
                                                ResourceRequirements.NONE),
                                        snapshot)
                                .allowed())
                .isTrue();
        assertThat(
                        guard.evaluate(
                                        new OperationGuard.OperationIntent(
                                                OperationKind.RETIRE,
                                                "host",
                                                "db",
                                                "v1",
                                                "request",
                                                ResourceRequirements.NONE),
                                        snapshot)
                                .allowed())
                .isFalse();
    }
}
