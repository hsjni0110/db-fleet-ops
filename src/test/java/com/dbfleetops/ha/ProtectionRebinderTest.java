package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.backup.application.BackupPolicyService;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.ha.application.ProtectionRebinder;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.topology.application.TopologyService;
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
class ProtectionRebinderTest {
    @Autowired EntityManager em;
    @Autowired ProtectionRebinder protection;
    @Autowired BackupPolicyService policies;

    @Test
    void restoredServiceQueuesOneBaselineOnlyAfterNewSourceObservation() {
        var run = restored();
        protection.tick(run.getId());
        assertThat(run.getProtectionBackupJobId()).isNull();
        var cluster = em.find(DatabaseCluster.class, run.getClusterId());
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        em.persist(
                new InstanceObservation(
                        database.getId(),
                        database.getInstanceId(),
                        cluster.getHostId(),
                        TopologyService.targetVersion(database),
                        "UP",
                        Instant.now()));
        protection.tick(run.getId());
        Long baseline = run.getProtectionBackupJobId();
        assertThat(baseline).isNotNull();
        em.flush();
        em.clear();
        protection.tick(run.getId());
        assertThat(em.find(TransitionRun.class, run.getId()).getProtectionBackupJobId())
                .isEqualTo(baseline);
        assertThat(em.find(OperationJob.class, baseline).getExpectedInstanceId())
                .isEqualTo(run.getTargetInstanceId());
        assertThat(em.find(TransitionRun.class, run.getId()).getProtectionState())
                .isEqualTo("DEGRADED");
    }

    @Test
    void replicaRepairKeepsOneIdentityAndDoesNotIncreaseTheConfiguredGoal() {
        var run = restored();
        var cluster = em.find(DatabaseCluster.class, run.getClusterId());
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        policies.configure(database.getId(), new BackupPolicyService.Input(false, 3600, 7));
        em.persist(
                new InstanceObservation(
                        database.getId(),
                        database.getInstanceId(),
                        cluster.getHostId(),
                        TopologyService.targetVersion(database),
                        "UP",
                        Instant.now()));
        var stale =
                new com.dbfleetops.replication.domain.ReplicaDeployment(
                        UUID.randomUUID().toString(),
                        cluster.getId(),
                        cluster.getHostId(),
                        run.getSourceUuid(),
                        3L);
        stale.seeded("old-replica", UUID.randomUUID().toString(), 0, "{}");
        em.persist(stale);
        protection.tick(run.getId());
        em.flush();
        em.clear();
        protection.tick(run.getId());
        var repairs =
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:cluster and"
                                        + " r.sourceUuid=:source",
                                com.dbfleetops.replication.domain.ReplicaDeployment.class)
                        .setParameter("cluster", cluster.getId())
                        .setParameter("source", run.getTargetUuid())
                        .getResultList();
        assertThat(repairs).hasSize(1);
        assertThat(repairs.getFirst().getJobId()).isNotNull();
        assertThat(em.find(DatabaseCluster.class, cluster.getId()).getTargetReplicas())
                .isEqualTo(1);
        assertThat(em.find(TransitionRun.class, run.getId()).getProtectionState())
                .isEqualTo("DEGRADED");
    }

    @Test
    void protectionRequiresVerifiedBackupAndReadyReplicas() {
        var run = restored();
        var cluster = em.find(DatabaseCluster.class, run.getClusterId());
        var database = em.find(ManagedDatabase.class, cluster.getPrimaryDatabaseId());
        em.persist(
                new InstanceObservation(
                        database.getId(),
                        database.getInstanceId(),
                        cluster.getHostId(),
                        TopologyService.targetVersion(database),
                        "UP",
                        Instant.now()));
        protection.tick(run.getId());
        var job = em.find(OperationJob.class, run.getProtectionBackupJobId());
        job.start(
                "worker",
                java.time.LocalDateTime.now(),
                java.time.LocalDateTime.now().plusMinutes(1));
        job.succeed(java.time.LocalDateTime.now(), "격리 복원 검증 통과");
        var task =
                com.dbfleetops.operation.task.domain.OperationTask.createForJob(
                        1L,
                        job.getId(),
                        com.dbfleetops.operation.task.domain.OperationTaskType.MYSQL_LOGICAL_BACKUP,
                        "{}");
        em.persist(task);
        em.flush();
        var artifact =
                new com.dbfleetops.backup.domain.BackupArtifact(
                        task.getId(),
                        database.getId(),
                        1L,
                        cluster.getHostId(),
                        run.getTargetInstanceId(),
                        "backup.sql",
                        "a".repeat(64),
                        run.getTargetUuid(),
                        "8.4.13",
                        true,
                        "{}",
                        Instant.now());
        em.persist(artifact);
        var replica =
                new com.dbfleetops.replication.domain.ReplicaDeployment(
                        UUID.randomUUID().toString(),
                        cluster.getId(),
                        cluster.getHostId(),
                        run.getTargetUuid(),
                        3L);
        replica.seeded("replica", UUID.randomUUID().toString(), 0, "{}");
        replica.routing(true, "ready", Instant.now());
        replica.observe(true, null, "{}", Instant.now());
        em.persist(replica);
        protection.tick(run.getId());
        assertThat(run.getProtectionState()).isEqualTo("DEGRADED");
        artifact.collected(
                "archive-1",
                Instant.now().toString(),
                "binlog.000001",
                100,
                "binlog.000001",
                100,
                Instant.now());
        protection.tick(run.getId());
        assertThat(run.getProtectionState()).isEqualTo("PROTECTED");
    }

    private TransitionRun restored() {
        String targetId = UUID.randomUUID().toString();
        String targetUuid = UUID.randomUUID().toString();
        var host = new ManagedHost(1L, UUID.randomUUID().toString());
        em.persist(host);
        var database =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                "protection",
                                "fleetops-db-" + targetId,
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        database.assignAgent(1L);
        database.linkInstance(targetId);
        em.persist(database);
        em.flush();
        var primary =
                new InstanceDeployment(
                        targetId, host.getId(), "mysql-8.4.13", "credential", database.getId(), 1L);
        primary.available("fleetops-db-" + targetId, targetUuid, 0);
        em.persist(primary);
        em.persist(
                DatabaseInstance.managed(
                        targetId, host.getId(), primary.getRuntimeId(), targetUuid));
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), primary, "reader", 1, 4);
        em.persist(cluster);
        var run =
                new TransitionRun(
                        UUID.randomUUID().toString(),
                        cluster.getId(),
                        2L,
                        TransitionGate.Intent.HA_FAILOVER,
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(),
                        targetId,
                        targetUuid,
                        1,
                        1);
        run.restored("{}");
        em.persist(run);
        policies.configure(database.getId(), new BackupPolicyService.Input(true, 3600, 7));
        return run;
    }
}
