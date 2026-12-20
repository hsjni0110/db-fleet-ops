package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.replication.application.ReplicaOperationService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

@SpringBootTest
@Transactional
class RecoveryPrimaryOwnershipTest {
    @Autowired EntityManager em;
    @Autowired ReplicaOperationService operations;
    @Autowired ObjectMapper json;

    @Test
    void nextReplicaUsesActualRecoveryCommandIdentityInsteadOfWorkflowJob() throws Exception {
        var host = new ManagedHost(1L, UUID.randomUUID().toString());
        em.persist(host);
        String sourceId = UUID.randomUUID().toString();
        var database =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                "orders",
                                "fleetops-db-" + sourceId,
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        database.assignAgent(1L);
        database.linkInstance(sourceId);
        em.persist(database);
        em.persist(new DatabaseCredential(database.getId(), "fleetops_admin", "test-ciphertext"));
        var source =
                new InstanceDeployment(
                        sourceId,
                        host.getId(),
                        "mysql-8.4.13",
                        "credential",
                        database.getId(),
                        71L,
                        sourceId);
        source.available("runtime", UUID.randomUUID().toString(), 0);
        em.persist(source);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        String replicaId = UUID.randomUUID().toString();
        var job =
                OperationJob.create(
                        JobType.REPLICA_CREATE,
                        database.getId(),
                        "operator",
                        replicaId,
                        replicaId,
                        LocalDateTime.now());
        em.persist(job);
        em.persist(
                new ReplicaDeployment(
                        replicaId,
                        cluster.getId(),
                        host.getId(),
                        source.getServerUuid(),
                        job.getId()));
        operations.start(job);
        var task =
                em.createQuery(
                                "select t from OperationTask t where t.operationJobId=:job",
                                OperationTask.class)
                        .setParameter("job", job.getId())
                        .getSingleResult();
        assertThat(
                        json.readTree(task.getParametersJson())
                                .path("source")
                                .path("CommandID")
                                .asText())
                .isEqualTo(sourceId);
    }
}
