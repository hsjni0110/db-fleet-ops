package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.application.TransitionService;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.dbfleetops.topology.domain.ManagedHost;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

@SpringBootTest
@Transactional
class BackupTransitionConflictTest {
    @Autowired EntityManager em;
    @Autowired TransitionService transitions;

    @Test
    void queuedBackupPreventsChangingItsPhysicalSource() {
        var host = new ManagedHost(1L, UUID.randomUUID().toString());
        em.persist(host);
        var source =
                new InstanceDeployment(
                        UUID.randomUUID().toString(),
                        host.getId(),
                        "mysql-8.4.13",
                        "credential",
                        1L,
                        1L);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        var target =
                DatabaseInstance.managed(
                        UUID.randomUUID().toString(),
                        host.getId(),
                        "target",
                        UUID.randomUUID().toString());
        em.persist(target);
        String id = UUID.randomUUID().toString();
        var job =
                OperationJob.create(
                        JobType.TRANSITION, 1L, "operator", id, id, LocalDateTime.now());
        em.persist(job);
        job.start("worker", LocalDateTime.now(), LocalDateTime.now().plusMinutes(1));
        em.persist(
                new TransitionRun(
                        id,
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.PLANNED_SWITCHOVER,
                        source.getId(),
                        UUID.randomUUID().toString(),
                        target.getId(),
                        target.getServerUuid(),
                        1,
                        0));
        var backup =
                OperationJob.create(
                        JobType.BACKUP,
                        1L,
                        "operator",
                        UUID.randomUUID().toString(),
                        LocalDateTime.now());
        backup.captureTarget("original-version", source.getId());
        em.persist(backup);
        var task =
                OperationTask.createForJob(
                        1L, job.getId(), OperationTaskType.MYSQL_TRANSITION, "{}");
        em.persist(task);
        assertThat(transitions.admit(task, job)).as("예약 생성 전 대기 백업도 출처 보호 대상").isNotNull();
        assertThat(
                        em.createQuery(
                                        "select count(r) from OperationReservation r where"
                                                + " r.hostId=:host",
                                        Long.class)
                                .setParameter("host", host.getId())
                                .getSingleResult())
                .isZero();
        assertThat(backup.getExpectedInstanceId()).isEqualTo(source.getId());
    }
}
