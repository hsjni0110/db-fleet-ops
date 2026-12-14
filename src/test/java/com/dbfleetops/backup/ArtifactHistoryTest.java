package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.backup.application.BackupArtifactService;
import com.dbfleetops.backup.domain.*;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

@SpringBootTest
@AutoConfigureMockMvc
class ArtifactHistoryTest {
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired CredentialCipher cipher;
    @Autowired BackupArtifactService artifacts;
    @Autowired MockMvc api;

    private Long database(Long agent) {
        var db =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                "history",
                                "db",
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        db.assignAgent(agent);
        db.linkInstance("history-instance");
        em.persist(db);
        em.flush();
        em.persist(new DatabaseCredential(db.getId(), "test", cipher.encrypt("test")));
        var policy = new BackupPolicy(db.getId());
        policy.configure(true, 3600, 7, Instant.now());
        em.persist(policy);
        return db.getId();
    }

    private void artifact(long id, Long db, Long agent, Instant created) {
        var a =
                new BackupArtifact(
                        id,
                        db,
                        agent,
                        "host",
                        "history-instance",
                        "/backup" + id,
                        "a".repeat(64),
                        "12345678-1234-1234-1234-123456789abc",
                        "8.4.13",
                        true,
                        "{\"artifactId\":" + id + "}",
                        created);
        a.collected(
                "archive-" + id,
                Instant.now().toString(),
                "bin.000001",
                100,
                "bin.000001",
                100,
                Instant.now());
        em.persist(a);
    }

    @Test
    void eachDatabaseRemainsCollectedBeyondOneHundredNewerArtifacts() {
        Long agent =
                tx.execute(
                        s -> {
                            var a =
                                    Agent.register(
                                            "history",
                                            "host",
                                            "127.0.0.1",
                                            "test",
                                            "1",
                                            "history-token");
                            em.persist(a);
                            em.flush();
                            var old = database(a.getId());
                            var frequent = database(a.getId());
                            artifact(97000, old, a.getId(), Instant.now().minusSeconds(1000));
                            for (int i = 0; i < 101; i++)
                                artifact(
                                        97001 + i,
                                        frequent,
                                        a.getId(),
                                        Instant.now().minusSeconds(200 - i));
                            return a.getId();
                        });
        assertThat(artifacts.targets(agent, "history-token"))
                .extracting(n -> n.path("backup").path("artifactId").asLong())
                .containsExactlyInAnyOrder(97000L, 97101L);
    }

    @Test
    void hourlySevenDayPolicyKeepsExpiredArtifactsReachable() throws Exception {
        Long db =
                tx.execute(
                        s -> {
                            var id = database(900L);
                            for (int i = 0; i < 180; i++)
                                artifact(
                                        98000 + i,
                                        id,
                                        900L,
                                        Instant.now().minusSeconds((180 - i) * 3600L));
                            return id;
                        });
        api.perform(get("/api/databases/" + db + "/protection/artifacts").param("offset", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(80))
                .andExpect(jsonPath("$[79].id").value(98000))
                .andExpect(jsonPath("$[79].deletionCandidate").value(true));
    }
}
