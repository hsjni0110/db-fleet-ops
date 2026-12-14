package com.dbfleetops.backup;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class BackupPolicyApiTest {
    @Autowired MockMvc api;

    @Test
    void rejectsPolicyWithoutExplicitPositiveBudgets() throws Exception {
        api.perform(
                        put("/api/databases/999/protection/policy")
                                .contentType("application/json")
                                .content(
                                        "{\"enabled\":true,\"intervalSeconds\":0,\"retentionDays\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Autowired com.dbfleetops.backup.application.BackupPolicyService policies;
    @Autowired jakarta.persistence.EntityManager em;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired java.time.Clock clock;

    @Test
    void scheduledBackupRunsOnceAcrossRepeatedTicks() {
        Long id =
                tx.execute(
                        status -> {
                            var db =
                                    com.dbfleetops.database.domain.ManagedDatabase.register(
                                            new com.dbfleetops.database.dto
                                                    .RegisterManagedDatabaseRequest(
                                                    "policy-test",
                                                    "db",
                                                    3306,
                                                    "orders",
                                                    com.dbfleetops.database.domain.DatabaseEngine
                                                            .MYSQL,
                                                    "test",
                                                    null,
                                                    null,
                                                    null));
                            em.persist(db);
                            em.flush();
                            return db.getId();
                        });
        policies.configure(
                id, new com.dbfleetops.backup.application.BackupPolicyService.Input(true, 60, 7));
        policies.tick(id);
        policies.tick(id);
        // 서비스 객체를 재생성해도 영속 일정과 동일 Job을 사용해야 한다.
        tx.executeWithoutResult(
                status ->
                        new com.dbfleetops.backup.application.BackupPolicyService(em, clock)
                                .tick(id));
        Long count =
                tx.execute(
                        status ->
                                em.createQuery(
                                                "select count(j) from OperationJob j where"
                                                        + " j.targetDatabaseId=:id",
                                                Long.class)
                                        .setParameter("id", id)
                                        .getSingleResult());
        org.assertj.core.api.Assertions.assertThat(count).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(policies.get(id).getNextDueAt())
                .isAfter(clock.instant());
    }
}
