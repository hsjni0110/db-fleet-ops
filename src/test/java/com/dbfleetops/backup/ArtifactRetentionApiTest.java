package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dbfleetops.backup.application.*;
import com.dbfleetops.backup.domain.*;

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
class ArtifactRetentionApiTest {
    @Autowired MockMvc api;
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired BackupArtifactService artifacts;
    @Autowired ArtifactRetentionService retention;

    @Test
    void retentionCannotDeletePinnedArtifacts() throws Exception {
        long id = 94001L;
        tx.executeWithoutResult(
                s -> {
                    var a =
                            new BackupArtifact(
                                    id,
                                    940L,
                                    1L,
                                    "host",
                                    "instance",
                                    "/backup/test.sql",
                                    "a".repeat(64),
                                    "12345678-1234-1234-1234-123456789abc",
                                    "8.4.13",
                                    true,
                                    "{}",
                                    Instant.now().minusSeconds(864000));
                    a.collected(
                            "archive-9",
                            Instant.now().toString(),
                            "bin.000001",
                            100,
                            "bin.000001",
                            100,
                            Instant.now());
                    em.persist(a);
                    var p = new BackupPolicy(940L);
                    p.configure(true, 3600, 1, Instant.now());
                    em.persist(p);
                });
        artifacts.pin(id, "run-9");
        api.perform(
                        post("/api/databases/940/protection/artifacts/" + id + "/retire")
                                .contentType("application/json")
                                .content(
                                        "{\"requestId\":\"12345678-1234-1234-1234-123456789abc\"}"))
                .andExpect(status().isConflict());
        String state = tx.execute(s -> em.find(BackupArtifact.class, id).getState());
        assertThat(state).isEqualTo("AVAILABLE");
    }

    @Test
    void concurrentPinAndRetirementHaveOnlyOneWinner() throws Exception {
        long id = 94002L, db = 941L;
        tx.executeWithoutResult(
                s -> {
                    var a =
                            new BackupArtifact(
                                    id,
                                    db,
                                    1L,
                                    "host",
                                    "instance",
                                    "/backup/test2.sql",
                                    "a".repeat(64),
                                    "12345678-1234-1234-1234-123456789abc",
                                    "8.4.13",
                                    true,
                                    "{}",
                                    Instant.now().minusSeconds(864000));
                    a.collected(
                            "archive-9",
                            Instant.now().toString(),
                            "bin.000001",
                            100,
                            "bin.000001",
                            100,
                            Instant.now());
                    em.persist(a);
                    var p = new BackupPolicy(db);
                    p.configure(false, 3600, 1, Instant.now());
                    em.persist(p);
                });
        var gate = new java.util.concurrent.CountDownLatch(1);
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var pin =
                    threads.submit(
                            () -> {
                                gate.await();
                                try {
                                    artifacts.pin(id, "run-race");
                                    return true;
                                } catch (org.springframework.web.server.ResponseStatusException e) {
                                    return false;
                                }
                            });
            var delete =
                    threads.submit(
                            () -> {
                                gate.await();
                                try {
                                    retention.retire(
                                            db, id, java.util.UUID.randomUUID().toString());
                                    return true;
                                } catch (org.springframework.web.server.ResponseStatusException e) {
                                    return false;
                                }
                            });
            gate.countDown();
            boolean pinned = pin.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    deleted = delete.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(pinned).isNotEqualTo(deleted);
            assertThat(artifacts.hasReferences(id)).isEqualTo(pinned);
            String state = tx.execute(s -> em.find(BackupArtifact.class, id).getState());
            assertThat(state).isEqualTo(pinned ? "AVAILABLE" : "DELETING");
        }
    }

    @Test
    void cancelBeforeDispatchRestoresUsableArtifact() throws Exception {
        long id = 94003L, db = 942L;
        tx.executeWithoutResult(
                s -> {
                    var a =
                            new BackupArtifact(
                                    id,
                                    db,
                                    1L,
                                    "host",
                                    "instance",
                                    "/backup/test3.sql",
                                    "a".repeat(64),
                                    "12345678-1234-1234-1234-123456789abc",
                                    "8.4.13",
                                    true,
                                    "{}",
                                    Instant.now().minusSeconds(864000));
                    a.collected(
                            "archive-9",
                            Instant.now().toString(),
                            "bin.000001",
                            100,
                            "bin.000001",
                            100,
                            Instant.now());
                    em.persist(a);
                    var p = new BackupPolicy(db);
                    p.configure(false, 3600, 1, Instant.now());
                    em.persist(p);
                });
        var deletion = retention.retire(db, id, java.util.UUID.randomUUID().toString());
        api.perform(post("/api/v1/jobs/" + deletion.get("jobId") + "/safety/cancel"))
                .andExpect(status().isOk());
        String state = tx.execute(s -> em.find(BackupArtifact.class, id).getState());
        assertThat(state).isEqualTo("AVAILABLE");
        artifacts.pin(id, "run-after-cancel");
    }
}
