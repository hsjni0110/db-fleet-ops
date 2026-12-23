package com.dbfleetops.recovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.domain.DatabaseRegistration;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.shared.application.required.AgentReader;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.*;

class RecoveryServiceTest {
    private final RecoveryRunRepository runs = mock(RecoveryRunRepository.class);
    private final RecoveryWorkRepository works = mock(RecoveryWorkRepository.class);
    private final ManagedDatabaseRepository databases = mock(ManagedDatabaseRepository.class);
    private final RecoveryBackupSource backups = mock(RecoveryBackupSource.class);
    private final JobStore jobs = mock(JobStore.class);
    private final RecoveryService service = service(Clock.systemUTC());

    private RecoveryService service(Clock clock) {
        return new RecoveryService(
                runs,
                works,
                databases,
                mock(AgentReader.class),
                jobs,
                new ObjectMapper(),
                clock,
                backups,
                mock(com.dbfleetops.topology.application.TopologyService.class),
                mock(
                        com.dbfleetops.recovery.application.required.RecoveryServiceTransitions
                                .class));
    }

    @Test
    void expiredApprovalCannotReachServiceCutover() {
        var run = prepare();
        run.verifying();
        run.complete(
                run.getCandidateId(),
                "v1",
                List.of(
                        new RecoveryRun.Check("technical", "무결성", "통과", null),
                        new RecoveryRun.Check("business", "업무 규칙", "0", null),
                        new RecoveryRun.Check("request:102", "요청", "10002", null)));
        run.approve();
        var expiredService =
                service(Clock.fixed(run.getApprovalExpiresAt(), java.time.ZoneOffset.UTC));
        assertThatThrownBy(
                        () ->
                                expiredService.switchService(
                                        1L,
                                        3L,
                                        new com.dbfleetops.recovery.application.required
                                                .RecoveryServiceTransitions.Acceptance(
                                                "ce2caa9b-6f58-45ce-a66e-73410437af2a",
                                                true,
                                                true)))
                .hasMessageContaining("승인 만료");
    }

    private final ManagedDatabase db =
            ManagedDatabase.register(
                    new DatabaseRegistration(
                            "coupon",
                            "localhost",
                            3306,
                            "coupon_lab",
                            DatabaseEngine.MYSQL,
                            "DEV",
                            null,
                            null,
                            null));

    private RecoveryRun prepare() {
        when(backups.rulesMatch(anyLong(), any())).thenReturn(true);
        db.assignAgent(2L);
        when(databases.findById(1L)).thenReturn(Optional.of(db));
        var run =
                new RecoveryRun(
                        1L,
                        "RESUME_SERVICE",
                        "{}",
                        Map.of("technical", "통과", "business", "0", "request:102", "10002"));
        run.bindAgent(2L);
        run.start();
        run.attachJob(5L);
        when(runs.findLockedById(3L)).thenReturn(Optional.of(run));
        var work =
                new RecoveryWork(
                        1L,
                        2L,
                        3L,
                        "restore",
                        "{\"databaseName\":\"coupon\",\"schema\":\"coupon_lab\",\"host\":\"localhost\",\"port\":3306}");
        work.attach(5L);
        when(works.findByJobId(5L)).thenReturn(Optional.of(work));
        return run;
    }

    @Test
    void restoreAndReplayContinueButCannotApprove() {
        var run = prepare();
        var result = "{\"candidateId\":\"" + run.getCandidateId() + "\"}";
        assertThat(service.complete(5L, "restore", result).next().action()).isEqualTo("replay");
        assertThat(run.getStatus()).isEqualTo("REPLAYING");
        assertThat(service.complete(5L, "replay", result).next().action()).isEqualTo("verify");
        assertThat(run.getStatus()).isEqualTo("VERIFYING");
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void oldJobCannotUpdateNewCandidate() {
        var run = prepare();
        run.attachJob(6L);
        assertThatThrownBy(() -> service.complete(5L, "restore", "{}"))
                .hasMessageContaining("이전 복구 Job");
        assertThat(run.getStatus()).isEqualTo("RESTORING");
    }

    @Test
    void metadataChangeDuringApprovalInvalidatesResult() {
        var run = prepare();
        run.verifying();
        run.complete(
                run.getCandidateId(),
                "v1",
                List.of(
                        new RecoveryRun.Check("technical", "table", "통과", null),
                        new RecoveryRun.Check("business", "rule", "0", null),
                        new RecoveryRun.Check("request:102", "102", "10002", null)));
        run.beginApproval();
        db.changeMetadata("renamed", "DEV", null, null, null);
        var outcome = service.complete(5L, "verify", "{}");
        assertThat(outcome.passed()).isFalse();
        assertThat(run.getStatus()).isEqualTo("STALE");
    }

    @Test
    void missingPurposeOrPlanTokenIsRejectedBeforeWorkLookup() {
        assertThatThrownBy(
                        () ->
                                service.preview(
                                        1L,
                                        new RecoveryService.PlanRequest(null, null, null, null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(
                        () ->
                                service.create(
                                        1L,
                                        new RecoveryService.PlanRequest(
                                                "INSPECT", null, null, null)))
                .hasMessageContaining("토큰 필수");
        verifyNoInteractions(works);
    }

    @Test
    void readsDoNotLockOrReconcileFailedJobs() {
        var run = prepare();
        when(runs.findById(3L)).thenReturn(Optional.of(run));
        when(runs.findTop30ByDatabaseIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(run));
        assertThat(service.get(1L, 3L)).isSameAs(run);
        assertThat(service.history(1L)).containsExactly(run);
        assertThat(run.getStatus()).isEqualTo("RESTORING");
        verify(runs, never()).findLockedById(anyLong());
        verifyNoInteractions(jobs);
    }

    @Test
    void explicitSynchronizationReflectsJobFailureWithoutPolling() {
        var run = prepare();
        var job =
                com.dbfleetops.operation.job.domain.OperationJob.create(
                        com.dbfleetops.operation.job.domain.JobType.RECOVERY,
                        1L,
                        "recovery",
                        "key",
                        "{}",
                        java.time.LocalDateTime.now());
        job.start(
                "worker",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        job.fail(java.time.LocalDateTime.now(), "FAILED", "failure");
        when(jobs.findById(5L)).thenReturn(Optional.of(job));
        service.synchronize(1L, 3L);
        assertThat(run.getStatus()).isEqualTo("EXECUTION_FAILED");
        assertThat(works.findByJobId(5L).orElseThrow().getStatus()).isEqualTo("FAILED");
    }

    @Test
    void explicitSynchronizationInvalidatesChangedBindingWithoutPolling() {
        var run = prepare();
        run.fail("failed");
        db.changeMetadata("renamed", "DEV", null, null, null);
        service.synchronize(1L, 3L);
        assertThat(run.getStatus()).isEqualTo("STALE");
    }

    @Test
    void preparationPollingDoesNotReconcileButScheduledRefreshDoes() {
        var work = new RecoveryWork(1L, 2L, null, "plan", "{}");
        work.attach(5L);
        when(works.findById(7L)).thenReturn(Optional.of(work));
        var job = mock(com.dbfleetops.operation.job.domain.OperationJob.class);
        when(job.getStatus()).thenReturn(com.dbfleetops.operation.job.domain.JobStatus.TIMED_OUT);
        when(jobs.findById(5L)).thenReturn(Optional.of(job));
        assertThat(service.preparation(1L, 7L).path("status").asText()).isEqualTo("PENDING");
        verify(jobs, never()).findById(anyLong());
        service.synchronizePreparation(7L);
        assertThat(work.getStatus()).isEqualTo("FAILED");
        assertThat(service.preparation(1L, 7L).path("status").asText()).isEqualTo("FAILED");
    }
}
