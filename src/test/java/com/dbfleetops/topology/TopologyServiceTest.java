package com.dbfleetops.topology;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.domain.DatabaseRegistration;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.topology.application.TopologyService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.UUID;

@SpringBootTest
class TopologyServiceTest {
    @Autowired TopologyService topology;
    @Autowired AgentService agents;
    @Autowired ManagedDatabaseRepository databases;
    @Autowired com.dbfleetops.topology.adapter.ManagedVolumeRepository volumes;
    @Autowired com.dbfleetops.topology.adapter.DatabaseInstanceRepository instances;

    @Test
    void managedIdentityCannotBeReplacedByObservedDifferentServer() {
        var a =
                agents.register(
                        new RegisterAgentRequest("managed", "host", "ip", "linux", "arm64", "1"));
        String host = topology.bindHost(a.agentId(), a.agentToken(), UUID.randomUUID().toString());
        String id = UUID.randomUUID().toString(), uuid = UUID.randomUUID().toString();
        instances.save(
                com.dbfleetops.topology.domain.DatabaseInstance.managed(id, host, "runtime", uuid));
        var db =
                ManagedDatabase.register(
                        new DatabaseRegistration(
                                "orders",
                                "db",
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        db.assignAgent(a.agentId());
        db.linkInstance(id);
        databases.save(db);
        assertThatThrownBy(
                        () ->
                                topology.observe(
                                        a.agentId(),
                                        a.agentToken(),
                                        db.getId(),
                                        topology.targetVersion(db),
                                        UUID.randomUUID().toString(),
                                        "UP",
                                        Instant.now()))
                .hasMessageContaining("관리형");
        assertThat(databases.findById(db.getId()).orElseThrow().getInstanceId()).isEqualTo(id);
    }

    @Test
    void hostBindingSurvivesRestartAndRejectsAnotherAgent() {
        var a = agents.register(new RegisterAgentRequest("a", "host", "ip", "linux", "arm64", "1"));
        var b = agents.register(new RegisterAgentRequest("b", "host", "ip", "linux", "arm64", "1"));
        String daemon = UUID.randomUUID().toString();
        var first = topology.bindHost(a.agentId(), a.agentToken(), daemon);
        assertThat(topology.bindHost(a.agentId(), a.agentToken(), daemon)).isEqualTo(first);
        assertThatThrownBy(() -> topology.bindHost(b.agentId(), b.agentToken(), daemon))
                .hasMessageContaining("이미");
        assertThatThrownBy(() -> topology.bindHost(a.agentId(), "wrong", daemon))
                .hasMessageContaining("인증");
    }

    @Test
    void observationPreservesExternalOwnershipAndRejectsOldConnection() {
        var a = agents.register(new RegisterAgentRequest("o", "host", "ip", "linux", "arm64", "1"));
        topology.bindHost(a.agentId(), a.agentToken(), UUID.randomUUID().toString());
        var db =
                ManagedDatabase.register(
                        new DatabaseRegistration(
                                "orders",
                                "db",
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        db.assignAgent(a.agentId());
        databases.save(db);
        var target = topology.targetVersion(db);
        String uuid = UUID.randomUUID().toString();
        topology.observe(
                a.agentId(), a.agentToken(), db.getId(), target, uuid, "UP", Instant.now());
        var view = topology.view(db.getId());
        assertThat(view.ownership()).isEqualTo("EXTERNAL");
        assertThat(view.serverUuid()).isEqualTo(uuid);
        assertThat(view.status()).isEqualTo("UP");
        assertThat(view.hostId()).isNull();
        // 관측 Agent 호스트를 원격 DB의 실제 호스트라고 추정하지 않는다.
        assertThat(view.observerHostId()).isNotNull();
        assertThatThrownBy(
                        () ->
                                topology.observe(
                                        a.agentId(),
                                        a.agentToken(),
                                        db.getId(),
                                        target,
                                        uuid,
                                        "UP",
                                        Instant.now().minusSeconds(90)))
                .hasMessageContaining("관측");
        db.changeConnection("other", 3306, "orders", DatabaseEngine.MYSQL);
        databases.save(db);
        assertThat(topology.view(db.getId()).status()).isEqualTo("UNKNOWN");
        assertThatThrownBy(
                        () ->
                                topology.observe(
                                        a.agentId(),
                                        a.agentToken(),
                                        db.getId(),
                                        target,
                                        uuid,
                                        "UP",
                                        Instant.now()))
                .hasMessageContaining("변경");
    }

    @Test
    void recoveryResourceKeepsOwnedIdentityWithoutChangingSource() {
        var a = agents.register(new RegisterAgentRequest("r", "host", "ip", "linux", "arm64", "1"));
        String host = topology.bindHost(a.agentId(), a.agentToken(), UUID.randomUUID().toString());
        String candidate = UUID.randomUUID().toString();
        var receipt =
                new TopologyService.RecoveryResource(
                        host, candidate, candidate, "container-id", UUID.randomUUID().toString());
        topology.recordRecovery(a.agentId(), candidate, receipt);
        topology.recordRecovery(a.agentId(), candidate, receipt);
        assertThatThrownBy(
                        () ->
                                topology.recordRecovery(
                                        a.agentId(), UUID.randomUUID().toString(), receipt))
                .hasMessageContaining("복구");
    }

    @Test
    void missingDaemonDoesNotUnbindKnownHost() {
        var a =
                agents.register(
                        new RegisterAgentRequest("missing", "host", "ip", "linux", "arm64", "1"));
        String daemon = UUID.randomUUID().toString();
        String host = topology.bindHost(a.agentId(), a.agentToken(), daemon);
        assertThat(topology.bindHost(a.agentId(), a.agentToken(), null)).isEqualTo(host);
        assertThatThrownBy(
                        () ->
                                topology.bindHost(
                                        a.agentId(), a.agentToken(), UUID.randomUUID().toString()))
                .hasMessageContaining("변경");
    }

    @Test
    void concurrentFirstDaemonBindingHasOnlyOneWinner() throws Exception {
        var a =
                agents.register(
                        new RegisterAgentRequest("race", "host", "ip", "linux", "arm64", "1"));
        topology.bindHost(a.agentId(), a.agentToken(), null);
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> bind =
                    () -> {
                        ready.countDown();
                        start.await();
                        try {
                            topology.bindHost(
                                    a.agentId(), a.agentToken(), UUID.randomUUID().toString());
                            return true;
                        } catch (org.springframework.web.server.ResponseStatusException e) {
                            return false;
                        }
                    };
            var first = pool.submit(bind);
            var second = pool.submit(bind);
            ready.await();
            start.countDown();
            assertThat(
                            java.util.List.of(first.get(), second.get()).stream()
                                    .filter(Boolean::booleanValue)
                                    .count())
                    .isEqualTo(1);
        }
    }

    @Test
    void failedRecoveryVolumeRemainsVisibleWithoutServerUuid() {
        var a =
                agents.register(
                        new RegisterAgentRequest("partial", "host", "ip", "linux", "arm64", "1"));
        String host = topology.bindHost(a.agentId(), a.agentToken(), UUID.randomUUID().toString());
        String candidate = UUID.randomUUID().toString();
        topology.recordRecovery(
                a.agentId(),
                candidate,
                new TopologyService.RecoveryResource(
                        host, candidate, candidate, null, null, "REQUIRES_INSPECTION"));
        var volume = volumes.findById(candidate).orElseThrow();
        assertThat(volume.getInstanceId()).isEqualTo(candidate);
        assertThat(volume.getRetentionState()).isEqualTo("REQUIRES_INSPECTION");
    }
}
