package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.backup.application.BackupPolicyService;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.operation.job.domain.OperationJob;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@SpringBootTest
@Transactional
class TransitionBackupPolicyTest {
    @Autowired EntityManager em;
    @Autowired BackupPolicyService policies;
    @Autowired Clock clock;

    @Test
    void transitionRequestsOneBackupOfTheNewPhysicalSource() {
        var database = database();
        policies.configure(database.getId(), new BackupPolicyService.Input(true, 3600, 7));
        String transitionId = UUID.randomUUID().toString();
        Long first =
                policies.requestTransitionBaseline(
                        database.getId(), transitionId, database.getInstanceId());
        assertThat(first).isNotNull();
        em.flush();
        em.clear();
        Long repeated =
                new BackupPolicyService(em, clock)
                        .requestTransitionBaseline(
                                database.getId(), transitionId, database.getInstanceId());
        assertThat(repeated).isEqualTo(first);
        assertThat(em.find(OperationJob.class, first).getExpectedInstanceId())
                .isEqualTo(database.getInstanceId());
        assertThat(policies.tick(database.getId())).isNull();
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.targetDatabaseId=:id",
                                        Long.class)
                                .setParameter("id", database.getId())
                                .getSingleResult())
                .isEqualTo(1);
    }

    @Test
    void transitionCannotEnableDisabledBackupPolicy() {
        var database = database();
        policies.configure(database.getId(), new BackupPolicyService.Input(false, 3600, 7));
        assertThat(
                        policies.requestTransitionBaseline(
                                database.getId(),
                                UUID.randomUUID().toString(),
                                database.getInstanceId()))
                .isNull();
        assertThat(policies.get(database.getId()).isEnabled()).isFalse();
    }

    @Test
    void obsoleteTransitionCannotScheduleBackupOfAnotherPrimary() {
        var database = database();
        policies.configure(database.getId(), new BackupPolicyService.Input(true, 3600, 7));
        assertThat(
                        policies.requestTransitionBaseline(
                                database.getId(),
                                UUID.randomUUID().toString(),
                                UUID.randomUUID().toString()))
                .isNull();
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.targetDatabaseId=:id",
                                        Long.class)
                                .setParameter("id", database.getId())
                                .getSingleResult())
                .isZero();
    }

    private ManagedDatabase database() {
        var database =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                "transition-backup",
                                "new-primary",
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        database.linkInstance(UUID.randomUUID().toString());
        em.persist(database);
        em.flush();
        return database;
    }
}
