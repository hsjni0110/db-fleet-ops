package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.ha.application.*;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.topology.domain.*;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;

@SpringBootTest
class SharedHAObservationTest {
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired HAObservationStore store;
    private HAObservationService.Target target;
    private final Instant now = Instant.parse("2026-12-30T00:00:00Z");

    @BeforeEach
    void setup() {
        tx.executeWithoutResult(
                status -> {
                    var source =
                            new InstanceDeployment(
                                    UUID.randomUUID().toString(),
                                    "host",
                                    "mysql",
                                    "credential",
                                    1L,
                                    1L);
                    var cluster =
                            new DatabaseCluster(
                                    UUID.randomUUID().toString(), source, "reader", 1, 4);
                    var uuid = UUID.randomUUID().toString();
                    em.persist(cluster);
                    em.persist(
                            DatabaseInstance.managed(
                                    cluster.getPrimaryInstanceId(), "host", "runtime", uuid));
                    var config = new HAConfiguration(cluster.getId());
                    config.configure(true);
                    em.persist(config);
                    target =
                            new HAObservationService.Target(
                                    cluster.getId(),
                                    cluster.getPrimaryInstanceId(),
                                    uuid,
                                    "runtime",
                                    "host",
                                    1L,
                                    cluster.getTopologyVersion(),
                                    config.policy(),
                                    "user",
                                    "unused",
                                    true);
                });
    }

    private void publish(ObservationWindow.Path path, Instant at, boolean healthy) {
        store.save(
                target,
                path,
                new ObservationWindow.PathState(
                        true,
                        healthy ? 0 : 3,
                        healthy ? 2 : 0,
                        List.of("probe"),
                        at,
                        at.plusSeconds(6)),
                at);
    }

    private HAObservationService.Snapshot snapshot(Instant at) {
        // API와 메모리를 공유하지 않는 별도 서비스 인스턴스로 Worker 조회를 재현한다.
        var worker =
                new HAObservationService(
                        em,
                        mock(AgentRepository.class),
                        mock(CredentialCipher.class),
                        Clock.fixed(at, ZoneOffset.UTC),
                        mock(FailoverCoordinator.class),
                        store);
        return worker.snapshot(target.clusterId(), target.policy());
    }

    private void allHealthy() {
        for (var path : ObservationWindow.Path.values()) publish(path, now, true);
    }

    @Test
    void separateProcessReadsSharedHealthyPathsAndExpiresThem() {
        allHealthy();
        assertThat(snapshot(now.plusSeconds(1)).assessment().state())
                .isEqualTo(FailureAssessment.State.HEALTHY);
        assertThat(snapshot(now.plusSeconds(6)).assessment().state())
                .isEqualTo(FailureAssessment.State.UNKNOWN);
        assertThat(snapshot(now.minusSeconds(1)).assessment().state())
                .isEqualTo(FailureAssessment.State.UNKNOWN);
    }

    @Test
    void missingAgentReportIsStillUnknown() {
        publish(ObservationWindow.Path.DIRECT, now, true);
        publish(ObservationWindow.Path.SERVICE, now, true);
        assertThat(snapshot(now.plusSeconds(1)).assessment().state())
                .isEqualTo(FailureAssessment.State.UNKNOWN);
    }

    @Test
    void oldReportCannotOverwriteNewFailure() {
        allHealthy();
        publish(ObservationWindow.Path.DIRECT, now.plusSeconds(1), false);
        publish(ObservationWindow.Path.DIRECT, now, true);
        assertThat(
                        snapshot(now.plusSeconds(2))
                                .paths()
                                .get(ObservationWindow.Path.DIRECT)
                                .failures())
                .isEqualTo(3);
    }

    @Test
    void replacedRuntimeRejectsOldObservationAndLateReport() {
        allHealthy();
        tx.executeWithoutResult(
                status ->
                        em.find(DatabaseInstance.class, target.instanceId())
                                .promote("replacement"));
        publish(ObservationWindow.Path.MANAGEMENT, now.plusSeconds(1), true);
        assertThat(snapshot(now.plusSeconds(2)).paths()).isEmpty();
    }

    @Test
    void changedPolicyAndTopologyInvalidateObservations() {
        allHealthy();
        tx.executeWithoutResult(
                status -> em.find(HAConfiguration.class, target.clusterId()).configure(true));
        var policy =
                tx.execute(status -> em.find(HAConfiguration.class, target.clusterId()).policy());
        var cluster = tx.execute(status -> em.find(DatabaseCluster.class, target.clusterId()));
        assertThat(store.read(cluster, policy, now.plusSeconds(1))).isEmpty();
        tx.executeWithoutResult(
                status ->
                        em.find(DatabaseCluster.class, target.clusterId()).promote("new-primary"));
        assertThat(snapshot(now.plusSeconds(1)).paths()).isEmpty();
    }
}
