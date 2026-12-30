package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.ha.application.*;
import com.dbfleetops.ha.application.required.ReplicaLoadObservations;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.replication.application.*;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.persistence.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;

class ReadScalingCoordinatorTest {
    final EntityManager em = mock(EntityManager.class);
    final ClusterService clusters = mock(ClusterService.class);
    final ReplicaService replicas = mock(ReplicaService.class);
    final ReplicaLoadObservations load = mock(ReplicaLoadObservations.class);
    final ReplicaAdmissionService admission = mock(ReplicaAdmissionService.class);
    final HAObservationService ha = mock(HAObservationService.class);
    final FailoverCoordinator failover = mock(FailoverCoordinator.class);
    final Clock clock = mock(Clock.class);
    final ReadScalingState state = new ReadScalingState("c");
    final ReplicaService.View ready = mock(ReplicaService.View.class);
    final ReplicaService.View created = mock(ReplicaService.View.class);
    final OperationJob job = mock(OperationJob.class);
    ReadScalingService service;
    TypedQuery<TransitionRun> transitions;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        var cluster = mock(DatabaseCluster.class);
        when(clusters.require("c")).thenReturn(cluster);
        when(cluster.getId()).thenReturn("c");
        when(cluster.getHostId()).thenReturn("h");
        when(cluster.getPrimaryInstanceId()).thenReturn("p");
        when(cluster.getPrimaryDatabaseId()).thenReturn(1L);
        when(cluster.getMinimumReplicas()).thenReturn(1);
        when(cluster.getMaximumReplicas()).thenReturn(2);
        when(cluster.getTargetReplicas()).thenReturn(1);
        when(em.find(ReadScalingState.class, "c", LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(state);
        transitions = mock(TypedQuery.class, RETURNS_SELF);
        when(em.createQuery(anyString(), eq(TransitionRun.class))).thenReturn(transitions);
        when(transitions.getResultList()).thenReturn(List.of());
        TypedQuery<Long> count = mock(TypedQuery.class, RETURNS_SELF);
        when(em.createQuery(anyString(), eq(Long.class))).thenReturn(count);
        when(count.getSingleResult()).thenReturn(0L);
        when(ha.snapshot(eq("c"), any()))
                .thenReturn(
                        new HAObservationService.Snapshot(
                                new FailureAssessment(
                                        FailureAssessment.State.HEALTHY, "ok", List.of(), 1, false),
                                Map.of(),
                                "c",
                                "p",
                                1,
                                ReadScalePolicyTest.BASE));
        when(ready.eligible()).thenReturn(true);
        when(ready.state()).thenReturn("READY");
        when(ready.instanceId()).thenReturn("r");
        when(replicas.list("c")).thenReturn(List.of(ready));
        when(created.instanceId()).thenReturn("new");
        when(created.jobId()).thenReturn(99L);
        when(replicas.createForReadScaling(eq("c"), any())).thenReturn(created);
        when(em.find(OperationJob.class, 99L)).thenReturn(job);
        when(job.getStatus()).thenReturn(JobStatus.RUNNING);
        state.configure(true, 70, 25, 0, 60, 600, 300);
        service =
                new ReadScalingService(
                        em,
                        clusters,
                        replicas,
                        load,
                        new ObjectMapper().registerModule(new JavaTimeModule()),
                        clock,
                        admission,
                        ha,
                        failover);
    }

    void tick(int seconds, double hostCpu) {
        var sample =
                new ReadScalePolicy.Sample(
                        ReadScalePolicyTest.BASE.plusSeconds(seconds),
                        80,
                        80,
                        0.0,
                        100,
                        1,
                        hostCpu,
                        4L * 1024 * 1024 * 1024);
        when(clock.instant()).thenReturn(sample.end());
        when(load.read(anyList(), any(), anyBoolean()))
                .thenReturn(new ReplicaLoadObservations.Result(sample, null));
        service.tick("c");
    }

    @Test
    void agentSnapshotsAloneCreateExactlyOneJobAndWaitForRoutingEligibility() {
        for (int s = 0; s <= 75; s += 5) tick(s, 20);
        verify(replicas, times(1)).createForReadScaling(eq("c"), any());
        assertThat(state.getPendingJobId()).isEqualTo(99L);
        when(job.getStatus()).thenReturn(JobStatus.SUCCEEDED);
        tick(80, 20);
        assertThat(state.getPendingJobId()).isEqualTo(99L);
        when(created.eligible()).thenReturn(true);
        when(replicas.list("c")).thenReturn(List.of(ready, created));
        tick(85, 20);
        assertThat(state.getPendingJobId()).isNull();
        assertThat(state.needsEffectCheck()).isTrue();
    }

    @Test
    void hostSaturationPreventsCreation() {
        for (int s = 0; s <= 75; s += 5) tick(s, 90);
        verify(replicas, never()).createForReadScaling(anyString(), any());
        assertThat(state.getReason()).contains("호스트");
    }

    @Test
    void missingObservationResetsSustainedWindow() {
        for (int s = 0; s <= 50; s += 5) tick(s, 20);
        when(load.read(anyList(), any(), anyBoolean()))
                .thenReturn(new ReplicaLoadObservations.Result(null, "관측 만료"));
        service.tick("c");
        tick(60, 20);
        verify(replicas, never()).createForReadScaling(anyString(), any());
    }

    @Test
    void unfinishedBackupAndPastProtectionDoNotBlockExpansion() {
        var backup = new com.dbfleetops.backup.domain.BackupPolicy(1L);
        backup.configure(true, 3600, 7, ReadScalePolicyTest.BASE);
        when(em.find(com.dbfleetops.backup.domain.BackupPolicy.class, 1L)).thenReturn(backup);
        var previous = mock(TransitionRun.class);
        when(previous.getState()).thenReturn("SERVICE_RESTORED");
        when(previous.isServiceRestored()).thenReturn(true);
        when(previous.getTargetInstanceId()).thenReturn("p");
        when(previous.getProtectionState()).thenReturn("DEGRADED");
        when(transitions.getResultList()).thenReturn(List.of(previous));
        for (int s = 0; s <= 75; s += 5) tick(s, 20);
        verify(replicas, times(1)).createForReadScaling(eq("c"), any());
    }

    @Test
    void activeAndUncertainTransitionsStillBlockExpansion() {
        var transition = mock(TransitionRun.class);
        when(transitions.getResultList()).thenReturn(List.of(transition));
        for (String status : List.of("REQUESTED", "EXECUTING", "REQUIRES_INSPECTION")) {
            when(transition.getState()).thenReturn(status);
            for (int s = 0; s <= 75; s += 5) tick(s, 20);
            assertThat(state.getReason()).contains("전환 작업");
        }
        verify(replicas, never()).createForReadScaling(anyString(), any());
    }

    @Test
    void lowLoadForTenMinutesRetiresDespiteUnfinishedBackupAndProtection() {
        var backup = new com.dbfleetops.backup.domain.BackupPolicy(1L);
        backup.configure(true, 3600, 7, ReadScalePolicyTest.BASE);
        when(em.find(com.dbfleetops.backup.domain.BackupPolicy.class, 1L)).thenReturn(backup);
        var previous = mock(TransitionRun.class);
        when(previous.getState()).thenReturn("SERVICE_RESTORED");
        when(previous.isServiceRestored()).thenReturn(true);
        when(previous.getProtectionState()).thenReturn("DEGRADED");
        when(transitions.getResultList()).thenReturn(List.of(previous));
        when(created.retireJobId()).thenReturn(100L);
        when(replicas.retireForReadScaling(eq("c"), eq("r"), any())).thenReturn(created);
        when(clusters.require("c").getTargetReplicas()).thenReturn(2);
        when(replicas.list("c")).thenReturn(List.of(ready, ready));
        for (int seconds = 0; seconds <= 600; seconds += 5) {
            var sample =
                    new ReadScalePolicy.Sample(
                            ReadScalePolicyTest.BASE.plusSeconds(seconds),
                            1,
                            1,
                            0.0,
                            0,
                            0,
                            20,
                            4L * 1024 * 1024 * 1024);
            when(clock.instant()).thenReturn(sample.end());
            when(load.read(anyList(), any(), anyBoolean()))
                    .thenReturn(new ReplicaLoadObservations.Result(sample, null));
            service.tick("c");
        }
        verify(replicas, times(1)).retireForReadScaling(eq("c"), eq("r"), any());
        assertThat(state.getPendingJobId()).isEqualTo(100L);
    }

    @Test
    void budgetBlockPersistsAndRetriesWithoutAnotherSustainedWindow() {
        when(admission.scaleOutBlockReason("c")).thenReturn("예약 CPU 예산 부족");
        for (int seconds = 0; seconds <= 70; seconds += 5) tick(seconds, 20);
        assertThat(state.getLastScaleOutBlockedReason()).isEqualTo("예약 CPU 예산 부족");
        assertThat(state.getLastScaleOutBlockedAt())
                .isEqualTo(ReadScalePolicyTest.BASE.plusSeconds(70));
        state.decision("부하 기준 미달");
        assertThat(state.getLastScaleOutBlockedReason()).isEqualTo("예약 CPU 예산 부족");
        when(admission.scaleOutBlockReason("c")).thenReturn(null);
        tick(75, 20);
        verify(replicas, times(1)).createForReadScaling(eq("c"), any());
    }
}
