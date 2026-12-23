package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import com.dbfleetops.replication.application.ReplicationObservationService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@SpringBootTest
@Transactional
class ReplicationObservationIsolationTest {
    @Autowired EntityManager em;
    @Autowired AgentService agents;
    @Autowired ReplicationObservationService observations;
    @Autowired ObjectMapper json;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void quarantinedOldLineageCannotDisableNewPrimaryWrites(boolean writable) {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "routing", "host", "ip", "linux", "arm64", "test"));
        var host = new ManagedHost(agent.agentId(), UUID.randomUUID().toString());
        em.persist(host);
        var current =
                new InstanceDeployment(
                        UUID.randomUUID().toString(),
                        host.getId(),
                        "mysql-8.4.13",
                        "credential",
                        1L,
                        1L);
        String currentUuid = UUID.randomUUID().toString();
        em.persist(DatabaseInstance.managed(current.getId(), host.getId(), "runtime", currentUuid));
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), current, "reader", 1, 4);
        em.persist(cluster);
        var oldReplica =
                new ReplicaDeployment(
                        UUID.randomUUID().toString(),
                        cluster.getId(),
                        host.getId(),
                        UUID.randomUUID().toString(),
                        2L);
        oldReplica.quarantine("old-runtime", "이전 출처", "{}");
        em.persist(oldReplica);
        var input =
                json.createObjectNode()
                        .put("observedAt", Instant.now().toString())
                        .put("primaryUuid", currentUuid)
                        .put("primaryWritable", writable);
        var routing =
                observations.observe(
                        agent.agentId(),
                        agent.agentToken(),
                        oldReplica.getId(),
                        cluster.getTopologyVersion(),
                        input);
        assertThat(routing.mode()).isEqualTo("maint");
        assertThat((Object) routing.primaryReady()).as("이전 출처의 사본은 자신의 읽기 경로만 차단").isNull();
        var currentReplica =
                new ReplicaDeployment(
                        UUID.randomUUID().toString(),
                        cluster.getId(),
                        host.getId(),
                        currentUuid,
                        3L);
        currentReplica.quarantine("current-runtime", "적용 오류", "{}");
        em.persist(currentReplica);
        var currentRoute =
                observations.observe(
                        agent.agentId(),
                        agent.agentToken(),
                        currentReplica.getId(),
                        cluster.getTopologyVersion(),
                        input);
        assertThat(currentRoute.primaryReady()).as("현재 출처의 쓰기 관측은 유지").isEqualTo(writable);
    }
}
