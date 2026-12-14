package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.backup.application.BackupArtifactService;
import com.dbfleetops.backup.domain.BackupArtifact;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

@SpringBootTest
class BinlogPublicationTest {
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired BackupArtifactService artifacts;
    @Autowired ObjectMapper json;

    @Test
    void rejectsBackwardAndUnprovenBoundaries() throws Exception {
        Long agent =
                tx.execute(
                        s -> {
                            var a =
                                    Agent.register(
                                            "publication",
                                            "host",
                                            "127.0.0.1",
                                            "test",
                                            "1",
                                            "token");
                            em.persist(a);
                            em.flush();
                            return a.getId();
                        });
        long id = 95001L;
        String uuid = "12345678-1234-1234-1234-123456789abc";
        tx.executeWithoutResult(
                s -> {
                    var a =
                            new BackupArtifact(
                                    id,
                                    950L,
                                    agent,
                                    "host",
                                    "instance",
                                    "/backup.sql",
                                    "a".repeat(64),
                                    uuid,
                                    "8.4.13",
                                    true,
                                    "{\"position\":{\"file\":\"bin.000001\",\"position\":4}}",
                                    Instant.parse("2026-12-01T00:00:00Z"));
                    a.collected(
                            "archive-9",
                            "2026-12-02T00:00:00Z",
                            "bin.000001",
                            100,
                            "bin.000001",
                            100,
                            Instant.now());
                    em.persist(a);
                });
        var report =
                json.readTree(
                        "{\"archiveId\":\"archive-10\",\"serverUuid\":\""
                                + uuid
                                + "\",\"confirmedAt\":\"2026-12-02T00:00:00Z\",\"received\":{\"file\":\"bin.000001\",\"position\":100},\"confirmed\":{\"file\":\"bin.000001\",\"position\":90},\"logs\":[{\"name\":\"bin.000001\",\"start\":4,\"end\":90,\"checksum\":\""
                                + "b".repeat(64)
                                + "\"}]}");
        assertThatThrownBy(() -> artifacts.report(agent, "token", id, report))
                .hasMessageContaining("확정");
        ((com.fasterxml.jackson.databind.node.ObjectNode) report.path("confirmed"))
                .put("position", 101);
        assertThatThrownBy(() -> artifacts.report(agent, "token", id, report))
                .hasMessageContaining("확정");
        String stored = tx.execute(s -> em.find(BackupArtifact.class, id).getArchiveId());
        assertThat(stored).isEqualTo("archive-9");
    }

    @Test
    void earlierPointUsesOlderRetainedBackup() {
        tx.executeWithoutResult(
                s -> {
                    for (int i = 0; i < 2; i++) {
                        long id = 95101L + i;
                        String day = i == 0 ? "01" : "03";
                        var a =
                                new BackupArtifact(
                                        id,
                                        951L,
                                        1L,
                                        "host",
                                        "instance",
                                        "/backup" + id,
                                        "a".repeat(64),
                                        "12345678-1234-1234-1234-123456789abc",
                                        "8.4.13",
                                        true,
                                        "{\"artifactId\":" + id + "}",
                                        Instant.parse("2026-12-" + day + "T00:00:00Z"));
                        a.collected(
                                "archive-" + id,
                                "2026-12-04T00:00:00Z",
                                "bin.000001",
                                100,
                                "bin.000001",
                                100,
                                Instant.now());
                        em.persist(a);
                    }
                });
        assertThat(
                        artifacts
                                .recoveryBackup(951L, 1L, Instant.parse("2026-12-02T00:00:00Z"))
                                .path("artifactId")
                                .asLong())
                .isEqualTo(95101L);
    }
}
