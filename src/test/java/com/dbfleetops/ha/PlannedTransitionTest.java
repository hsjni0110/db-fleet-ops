package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dbfleetops.ha.application.TransitionService;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceDeployment;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@SpringBootTest
@Transactional
class PlannedTransitionTest {
    @Autowired EntityManager em;
    @Autowired TransitionService transitions;

    @Test
    void repeatedOperatorRequestKeepsOneBoundJob() {
        var fixture = fixture();
        var first = transitions.requestSwitchover(fixture.clusterId(), fixture.request());
        em.flush();
        em.clear();
        var again = transitions.requestSwitchover(fixture.clusterId(), fixture.request());
        assertThat(first.getJobId()).isEqualTo(again.getJobId());
        assertThat(first.getIntent()).isEqualTo(TransitionGate.Intent.PLANNED_SWITCHOVER);
        assertThat(first.getTargetInstanceId()).isEqualTo(fixture.request().targetInstanceId());
        var job = em.find(OperationJob.class, first.getJobId());
        assertThat(job.getRequestPayload()).isEqualTo(first.getId());
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.idempotencyKey=:key",
                                        Long.class)
                                .setParameter("key", fixture.request().requestId())
                                .getSingleResult())
                .isEqualTo(1);
    }

    @Test
    void changedTopologyRejectsNewOperatorRequest() {
        var fixture = fixture();
        em.find(DatabaseCluster.class, fixture.clusterId()).changed();
        assertThatThrownBy(
                        () -> transitions.requestSwitchover(fixture.clusterId(), fixture.request()))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.idempotencyKey=:key",
                                        Long.class)
                                .setParameter("key", fixture.request().requestId())
                                .getSingleResult())
                .isZero();
    }

    @Test
    void repeatedRequestCannotChangeTarget() {
        var fixture = fixture();
        transitions.requestSwitchover(fixture.clusterId(), fixture.request());
        var changed =
                new TransitionService.SwitchoverRequest(
                        fixture.request().requestId(), UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> transitions.requestSwitchover(fixture.clusterId(), changed))
                .isInstanceOf(ResponseStatusException.class);
    }

    private Fixture fixture() {
        String sourceId = UUID.randomUUID().toString();
        String sourceUuid = UUID.randomUUID().toString();
        var source = new InstanceDeployment(sourceId, "host", "mysql-8.4.13", "credential", 1L, 1L);
        source.available("fleetops-db-" + sourceId, sourceUuid, 3306);
        em.persist(source);
        em.persist(DatabaseInstance.managed(sourceId, "host", source.getRuntimeId(), sourceUuid));
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        cluster.routingReady("proxy", 3306, 3307);
        em.persist(cluster);
        String targetId = UUID.randomUUID().toString();
        String targetUuid = UUID.randomUUID().toString();
        var replica = new ReplicaDeployment(targetId, cluster.getId(), "host", sourceUuid, 2L);
        replica.seeded("fleetops-db-" + targetId, targetUuid, 0, "{}");
        em.persist(replica);
        em.persist(DatabaseInstance.managed(targetId, "host", replica.getRuntimeId(), targetUuid));
        return new Fixture(
                cluster.getId(),
                new TransitionService.SwitchoverRequest(UUID.randomUUID().toString(), targetId, 1));
    }

    private record Fixture(String clusterId, TransitionService.SwitchoverRequest request) {}
}
