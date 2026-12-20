package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.replication.application.ReplicaService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@SpringBootTest
@Transactional
class ReplicaSourceBindingTest {
    @Autowired EntityManager em;
    @Autowired ReplicaService replicas;

    @Test
    void oldSourceReplicaIsNotReadyImmediatelyAfterPrimaryChanges() {
        String sourceId = UUID.randomUUID().toString();
        String sourceUuid = UUID.randomUUID().toString();
        var source = new InstanceDeployment(sourceId, "host", "mysql-8.4.13", "credential", 1L, 1L);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        em.persist(DatabaseInstance.managed(sourceId, "host", "source-runtime", sourceUuid));
        var replica =
                new ReplicaDeployment(
                        UUID.randomUUID().toString(), cluster.getId(), "host", sourceUuid, 2L);
        replica.seeded("replica-runtime", UUID.randomUUID().toString(), 0, "{}");
        replica.observe(true, null, "{}", Instant.now());
        replica.routing(true, "ready", Instant.now());
        em.persist(replica);
        assertThat(replicas.readyForReadCheck(replica.getId())).isTrue();
        String promotedId = UUID.randomUUID().toString();
        em.persist(
                DatabaseInstance.managed(
                        promotedId, "host", "new-runtime", UUID.randomUUID().toString()));
        cluster.promote(promotedId);
        assertThat(replicas.readyForReadCheck(replica.getId()))
                .as("다음 관측 전에 이전 원본 사본을 읽기에서 제외")
                .isFalse();
    }
}
