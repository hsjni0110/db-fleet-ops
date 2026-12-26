package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.replication.application.ReplicaService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@SpringBootTest
@Transactional
class ReplicaViewIdentityTest {
    @Autowired EntityManager em;
    @Autowired ReplicaService replicas;
    @Autowired ObjectMapper json;

    @Test
    void resolvesRecordedSourceInsteadOfAssumingCurrentPrimary() {
        var cluster = cluster();
        String formerId = UUID.randomUUID().toString();
        String formerUuid = UUID.randomUUID().toString();
        em.persist(DatabaseInstance.managed(formerId, "host", "former-runtime", formerUuid));
        var replica = replica(cluster, formerUuid);
        assertThat(view(cluster).path("sourceInstanceId").asText()).isEqualTo(formerId);
        replica.stopped();
        assertThat(view(cluster).path("sourceInstanceId").asText()).isEqualTo(formerId);
    }

    @Test
    void unknownSourceStaysUnknownAndFreshnessReflectsStoredObservationAge() {
        var cluster = cluster();
        var replica = replica(cluster, "missing-source");
        var initial = view(cluster);
        assertThat(initial.has("sourceInstanceId")).isTrue();
        assertThat(initial.path("sourceInstanceId").isNull()).isTrue();
        assertThat(initial.path("observationFresh").asBoolean()).isFalse();
        replica.observe(false, "오류", "{}", Instant.now());
        assertThat(view(cluster).path("observationFresh").asBoolean()).isTrue();
        replica.observe(true, null, "{}", Instant.now().minusSeconds(16));
        assertThat(view(cluster).path("observationFresh").asBoolean()).isFalse();
    }

    @Test
    void suppliesServerEvaluationTimeForClientExpiry() {
        var cluster = cluster();
        var replica = replica(cluster, "missing-source");
        replica.observe(true, null, "{}", Instant.now());
        var before = Instant.now();
        var result = view(cluster);
        assertThat(result.hasNonNull("sampledAt")).isTrue();
        assertThat(Instant.parse(result.path("sampledAt").asText()))
                .isBetween(before, Instant.now());
    }

    @Test
    void exposesRoutingDeadlineEvenWhenReplicationObservationRemainsFresh() {
        var cluster = cluster();
        var replica = replica(cluster, "missing-source");
        var observedAt = Instant.now();
        replica.observe(true, null, "{}", observedAt);
        assertThat(view(cluster).path("validUntil").isNull()).isTrue();
        replica.routing(true, "ready", observedAt.minusSeconds(14));
        var result = view(cluster);
        assertThat(result.path("observationFresh").asBoolean()).isTrue();
        assertThat(Instant.parse(result.path("validUntil").asText()))
                .isEqualTo(observedAt.plusSeconds(1));
    }

    private JsonNode view(DatabaseCluster cluster) {
        return json.valueToTree(replicas.list(cluster.getId()).getFirst());
    }

    private ReplicaDeployment replica(DatabaseCluster cluster, String sourceUuid) {
        var replica =
                new ReplicaDeployment(
                        UUID.randomUUID().toString(), cluster.getId(), "host", sourceUuid, 987654L);
        em.persist(replica);
        return replica;
    }

    private DatabaseCluster cluster() {
        var source =
                new InstanceDeployment(
                        UUID.randomUUID().toString(), "host", "mysql", "credential", 1L, 1L);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        return cluster;
    }
}
