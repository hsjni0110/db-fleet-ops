package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.application.FailoverCoordinator;
import com.dbfleetops.ha.domain.FailureAssessment;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.InstanceDeployment;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@SpringBootTest
@Transactional
class FailoverCoordinatorTest {
    @Autowired EntityManager em;
    @Autowired FailoverCoordinator coordinator;
    @Autowired com.dbfleetops.ha.application.TransitionService transitions;

    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Test
    void policyUpdatesRequireConsentAndRejectStaleVersions() {
        String id = cluster();
        var current = coordinator.policy(id);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                controller.configure(
                                        id,
                                        new com.dbfleetops.ha.adapter.HAController.Configure(
                                                false,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                com.dbfleetops.ha.domain.FailoverStrategy
                                                        .BEST_EFFORT,
                                                false,
                                                current.version())))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .satisfies(
                        error ->
                                assertThat(
                                                ((org.springframework.web.server
                                                                        .ResponseStatusException)
                                                                error)
                                                        .getStatusCode()
                                                        .value())
                                        .isEqualTo(400));
        var updated =
                controller.configure(
                        id,
                        new com.dbfleetops.ha.adapter.HAController.Configure(
                                false,
                                null,
                                null,
                                null,
                                null,
                                null,
                                com.dbfleetops.ha.domain.FailoverStrategy.BEST_EFFORT,
                                true,
                                current.version()));
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.version()).isGreaterThan(current.version());
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                controller.configure(
                                        id,
                                        new com.dbfleetops.ha.adapter.HAController.Configure(
                                                true,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                com.dbfleetops.ha.domain.FailoverStrategy.LOSSLESS,
                                                false,
                                                current.version())))
                .satisfies(
                        error ->
                                assertThat(
                                                ((org.springframework.web.server
                                                                        .ResponseStatusException)
                                                                error)
                                                        .getStatusCode()
                                                        .value())
                                        .isEqualTo(409));
        assertThat(coordinator.policy(id)).isEqualTo(updated);
    }

    @Test
    @Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void recoveryObservationDoesNotHoldClusterWhileWaitingForJob() throws Exception {
        var tx =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        String id =
                tx.execute(
                        status -> {
                            String created = cluster();
                            coordinator.configure(created, true);
                            return created;
                        });
        var incident = tx.execute(status -> coordinator.record(id, 1, confirmed()));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var pending =
                    new java.util.concurrent.atomic.AtomicReference<
                            java.util.concurrent.Future<?>>();
            tx.executeWithoutResult(
                    status -> {
                        em.find(
                                com.dbfleetops.operation.job.domain.OperationJob.class,
                                incident.jobId(),
                                jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                        pending.set(
                                executor.submit(
                                        () -> {
                                            entered.countDown();
                                            coordinator.record(
                                                    id,
                                                    1,
                                                    new FailureAssessment(
                                                            FailureAssessment.State.HEALTHY,
                                                            "정상화",
                                                            List.of("fresh"),
                                                            1,
                                                            false));
                                        }));
                        try {
                            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                                    .isTrue();
                            // 경쟁 트랜잭션이 이미 잡힌 Job 잠금에 도달할 시간을 준다.
                            Thread.sleep(200);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        em.find(
                                DatabaseCluster.class,
                                id,
                                jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                    });
            pending.get().get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(
                            tx.<Boolean>execute(
                                    status ->
                                            em.find(
                                                            com.dbfleetops.operation.job.domain
                                                                    .OperationJob.class,
                                                            incident.jobId())
                                                    .isCancellationRequested()))
                    .isTrue();
        } finally {
            executor.shutdownNow();
            tx.executeWithoutResult(
                    status -> {
                        em.remove(
                                em.find(
                                        com.dbfleetops.ha.domain.FailureIncident.class,
                                        incident.incidentId()));
                        em.remove(
                                em.find(
                                        com.dbfleetops.operation.job.domain.OperationJob.class,
                                        incident.jobId()));
                        em.remove(em.find(com.dbfleetops.ha.domain.HAConfiguration.class, id));
                        em.remove(em.find(DatabaseCluster.class, id));
                    });
        }
    }

    @Autowired com.dbfleetops.ha.adapter.HAController controller;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void timingPolicySurvivesReloadAndToggleKeepsItsValues() throws Exception {
        String id = cluster();
        var request =
                json.readValue(
                        """
                        {"enabled":true,"intervalMillis":5000,"sqlTimeoutMillis":2000,
                         "freshnessMillis":15000,"failureThreshold":4,"recoveryThreshold":3}
                        """,
                        com.dbfleetops.ha.adapter.HAController.Configure.class);
        controller.configure(id, request);
        em.flush();
        em.clear();
        var policy = coordinator.policy(id);
        assertThat(policy.interval()).isEqualTo(java.time.Duration.ofSeconds(5));
        assertThat(policy.sqlTimeout()).isEqualTo(java.time.Duration.ofSeconds(2));
        assertThat(policy.freshness()).isEqualTo(java.time.Duration.ofSeconds(15));
        assertThat(policy.failureThreshold()).isEqualTo(4);
        assertThat(policy.recoveryThreshold()).isEqualTo(3);
        coordinator.configure(id, false);
        assertThat(coordinator.policy(id).interval()).isEqualTo(policy.interval());
        assertThat(coordinator.policy(id).version()).isGreaterThan(policy.version());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void changedPolicyRetriesOnlyConfirmedNoMutation(boolean uncertain) {
        String id = cluster();
        coordinator.configure(id, true);
        var first = coordinator.record(id, 1, confirmed());
        var incident = em.find(com.dbfleetops.ha.domain.FailureIncident.class, first.incidentId());
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, first.jobId());
        job.start(
                "test",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        job.fail(java.time.LocalDateTime.now(), "BLOCKED", "test");
        var run =
                new com.dbfleetops.ha.domain.TransitionRun(
                        incident.getId(),
                        id,
                        job.getId(),
                        com.dbfleetops.ha.domain.TransitionGate.Intent.HA_FAILOVER,
                        "source",
                        "source-uuid",
                        "target",
                        "target-uuid",
                        1,
                        1);
        if (uncertain) run.requireInspection("unknown", "{}");
        else run.blocked("no mutation", "{}");
        em.persist(run);
        incident.transitionStopped(!uncertain, "test");
        coordinator.configure(id, true);
        var second = coordinator.record(id, 2, confirmed());
        if (uncertain) assertThat(second.incidentId()).isEqualTo(first.incidentId());
        else {
            assertThat(second.incidentId()).isNotEqualTo(first.incidentId());
            assertThat(second.jobId()).isNotEqualTo(first.jobId());
            assertThat(em.find(com.dbfleetops.ha.domain.TransitionRun.class, first.incidentId()))
                    .isSameAs(run);
        }
    }

    @Test
    void currentIncidentStateIsReloadedBeforePolicyRetry() {
        String id = cluster();
        coordinator.configure(id, true);
        var first = coordinator.record(id, 1, confirmed());
        var incident = em.find(com.dbfleetops.ha.domain.FailureIncident.class, first.incidentId());
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, first.jobId());
        job.start(
                "test",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        job.fail(java.time.LocalDateTime.now(), "BLOCKED", "source stopped");
        var run =
                new com.dbfleetops.ha.domain.TransitionRun(
                        first.incidentId(),
                        id,
                        first.jobId(),
                        com.dbfleetops.ha.domain.TransitionGate.Intent.HA_FAILOVER,
                        "source",
                        "source-uuid",
                        "target",
                        "target-uuid",
                        1,
                        1);
        run.blocked("source stopped", "{}");
        em.persist(run);
        em.flush();
        // 결과 트랜잭션이 완료된 뒤에도 기존 영속성 컨텍스트에는 이전 CONFIRMED가 남은 상황입니다.
        em.createNativeQuery("update failure_incident set state='BLOCKED' where id=:id")
                .setParameter("id", first.incidentId())
                .executeUpdate();
        assertThat(incident.getState()).isEqualTo("CONFIRMED");
        coordinator.configure(id, true);
        var retry = coordinator.record(id, 2, confirmed());
        assertThat(retry.incidentId()).isNotEqualTo(first.incidentId());
        assertThat(incident.getState()).isEqualTo("RESOLVED");
    }

    @Test
    void queuedOldPolicyIsBlockedBeforeTaskAndCanRetryWithNewSnapshot() {
        String id = cluster();
        coordinator.configure(id, true);
        var first = coordinator.record(id, 1, confirmed());
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, first.jobId());
        job.start(
                "test",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        var updated =
                controller.configure(
                        id,
                        new com.dbfleetops.ha.adapter.HAController.Configure(
                                true,
                                null,
                                null,
                                null,
                                null,
                                null,
                                com.dbfleetops.ha.domain.FailoverStrategy.BEST_EFFORT,
                                true,
                                1L));
        assertThat(transitions.start(job)).isEqualTo("자동 전환 정책 변경");
        var run = em.find(com.dbfleetops.ha.domain.TransitionRun.class, first.incidentId());
        assertThat(run.getStrategy()).isEqualTo(com.dbfleetops.ha.domain.FailoverStrategy.LOSSLESS);
        assertThat(run.getPolicyVersion()).isEqualTo(1);
        assertThat(
                        em.find(com.dbfleetops.ha.domain.FailureIncident.class, first.incidentId())
                                .getState())
                .isEqualTo("BLOCKED");
        job.fail(java.time.LocalDateTime.now(), "BLOCKED", "policy changed");
        var retried = coordinator.record(id, updated.version(), confirmed());
        assertThat(retried.incidentId()).isNotEqualTo(first.incidentId());
        var next = em.find(com.dbfleetops.ha.domain.FailureIncident.class, retried.incidentId());
        assertThat(next.getJobStrategy())
                .isEqualTo(com.dbfleetops.ha.domain.FailoverStrategy.BEST_EFFORT);
        assertThat(next.isJobDataLossAccepted()).isTrue();
    }

    @Test
    void repeatedIncidentKeepsOneJobAcrossRestart() {
        String id = cluster();
        coordinator.configure(id, true);
        var first = coordinator.record(id, 1, confirmed());
        em.flush();
        em.clear();
        var restarted = new FailoverCoordinator(em);
        var repeated = restarted.record(id, 1, confirmed());
        assertThat(first.incidentId()).isNotNull();
        assertThat(first.jobId()).isNotNull();
        assertThat(repeated.incidentId()).isEqualTo(first.incidentId());
        assertThat(repeated.jobId()).isEqualTo(first.jobId());
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.idempotencyKey=:key",
                                        Long.class)
                                .setParameter("key", first.incidentId())
                                .getSingleResult())
                .isEqualTo(1);
    }

    @Test
    void evidenceSurvivesRestartAndMutationPreventsAutomaticRollback() {
        String id = cluster();
        coordinator.configure(id, true);
        var first = coordinator.record(id, 1, confirmed());
        em.flush();
        em.clear();
        var incident = em.find(com.dbfleetops.ha.domain.FailureIncident.class, first.incidentId());
        assertThat(incident.getProbeIds()).containsExactly("probe");
        incident.beginMutation();
        var recovered =
                coordinator.record(
                        id,
                        1,
                        new FailureAssessment(
                                FailureAssessment.State.HEALTHY,
                                "정상화",
                                List.of("healthy"),
                                1,
                                false));
        assertThat(recovered.state()).isEqualTo("TRANSITIONING");
        assertThat(
                        em.find(
                                        com.dbfleetops.operation.job.domain.OperationJob.class,
                                        first.jobId())
                                .isCancellationRequested())
                .isFalse();
    }

    @Test
    void disabledPolicyRecordsIncidentWithoutJob() {
        String id = cluster();
        coordinator.configure(id, false);
        var result = coordinator.record(id, 1, confirmed());
        assertThat(result.incidentId()).isNotNull();
        assertThat(result.jobId()).isNull();
    }

    @Test
    void enablingPolicyPreservesDetectionVersionAndUsesCurrentJobVersion() {
        String id = cluster();
        coordinator.configure(id, false);
        var detected = coordinator.record(id, 1, confirmed());
        coordinator.configure(id, true);
        var requested = coordinator.record(id, 2, confirmed());
        em.flush();
        em.clear();
        var incident =
                em.find(com.dbfleetops.ha.domain.FailureIncident.class, requested.incidentId());
        assertThat(requested.incidentId()).isEqualTo(detected.incidentId());
        assertThat(requested.jobId()).isNotNull();
        assertThat(incident.getPolicyVersion()).isEqualTo(1);
        assertThat(incident.getJobPolicyVersion()).isEqualTo(2);
    }

    @Test
    void recoveryBeforeMutationCancelsAutomaticJob() {
        String id = cluster();
        coordinator.configure(id, true);
        var failed = coordinator.record(id, 1, confirmed());
        var healthy =
                new FailureAssessment(
                        FailureAssessment.State.HEALTHY, "정상화", List.of("fresh"), 1, false);
        var recovered = coordinator.record(id, 1, healthy);
        assertThat(recovered.state()).isEqualTo("RESOLVED");
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, failed.jobId());
        assertThat(job.isCancellationRequested()).isTrue();
        var next = coordinator.record(id, 1, confirmed());
        assertThat(next.incidentId()).isNotEqualTo(failed.incidentId());
    }

    @Test
    void obsoleteTopologyCannotCreateIncident() {
        String id = cluster();
        coordinator.configure(id, true);
        em.find(DatabaseCluster.class, id).changed();
        assertThat(coordinator.record(id, 1, confirmed()).incidentId()).isNull();
    }

    @Test
    void missingCandidateRemainsARecordedBlockedAttempt() {
        String id = cluster();
        coordinator.configure(id, true);
        var incident = coordinator.record(id, 1, confirmed());
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, incident.jobId());
        job.start(
                "worker",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        assertThat(transitions.start(job)).isNotNull();
        em.flush();
        em.clear();
        assertThat(transitions.history(id)).hasSize(1);
        assertThat(transitions.history(id).getFirst().getState()).isEqualTo("BLOCKED");
        assertThat(transitions.statistics(id).attempts()).isEqualTo(1);
        assertThat(transitions.statistics(id).serviceRestored()).isZero();
        assertThat(transitions.statistics(id).blocked()).isEqualTo(1);
    }

    private FailureAssessment confirmed() {
        return new FailureAssessment(
                FailureAssessment.State.CONFIRMED, "경로 장애", List.of("probe"), 1, true);
    }

    private String cluster() {
        String id = UUID.randomUUID().toString();
        var primary =
                new InstanceDeployment(
                        UUID.randomUUID().toString(), "host", "mysql-8.4.13", "credential", 1L, 1L);
        em.persist(new DatabaseCluster(id, primary, "reader", 1, 4));
        return id;
    }
}
