package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;

@Tag("platform-acceptance")
class DataProtectionAcceptanceTest {
    @Test
    void rotationReconnectPreservesContinuousRange() throws Exception {
        try (var network = Network.newNetwork();
                var agent = new GenericContainer<>("fleetops-foundation-agent:step01")) {
            agent.withNetwork(network)
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
                    .withCommand("infinity")
                    .withFileSystemBind("/var/run/docker.sock", "/var/run/docker.sock")
                    .withCopyFileToContainer(
                            MountableFile.forHostPath("build/foundation-recovery.test", 0755),
                            "/tmp/protection.test")
                    .withEnv("FOUNDATION_DOCKER", "true")
                    .withEnv("FOUNDATION_NETWORK", network.getId());
            agent.start();
            var result =
                    agent.execInContainer(
                            "/tmp/protection.test",
                            "-test.v",
                            "-test.run",
                            "^TestProtectionCollectionIntegration$",
                            "-test.timeout",
                            "4m");
            Files.createDirectories(Path.of("build/reports/platform"));
            Files.writeString(
                    Path.of("build/reports/platform/protection.txt"),
                    result.getStdout() + result.getStderr());
            assertThat(result.getExitCode())
                    .withFailMessage(result.getStdout() + result.getStderr())
                    .isZero();
            assertThat(result.getStdout())
                    .contains(
                            "source=BOUND version=8.4 restart=IDEMPOTENT rotation=CONTINUOUS"
                                    + " corruption=BLOCKED")
                    .doesNotContain("SKIP");
        }
    }

    @Test
    void scheduledBackupProducesIsolatedVerifiedArtifact() throws Exception {
        var platform = new ProvisioningAcceptanceTest();
        platform.platformProfile = "api";
        try {
            platform.startPlatform();
            String id = java.util.UUID.randomUUID().toString();
            platform.resources.add(id);
            platform.request("POST", "/api/instances", platform.input(id), 202);
            var instance = platform.await(id, "AVAILABLE");
            long databaseId = instance.path("databaseId").asLong();
            var setup =
                    platform.agent.execInContainer(
                            "docker",
                            "exec",
                            "fleetops-db-" + id,
                            "sh",
                            "-c",
                            "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'CREATE TABLE"
                                    + " orders.stock(id INT PRIMARY KEY, quantity INT); INSERT INTO"
                                    + " orders.stock VALUES(1,10)'");
            assertThat(setup.getExitCode()).isZero();
            var dumpProbe =
                    platform.agent.execInContainer(
                            "docker",
                            "exec",
                            "fleetops-db-" + id,
                            "sh",
                            "-c",
                            "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysqldump -hfleetops-db-"
                                    + id
                                    + " -ufleetops_admin --single-transaction --routines --triggers"
                                    + " --events --set-gtid-purged=OFF --source-data=2 orders"
                                    + " >/dev/null");
            assertThat(dumpProbe.getExitCode()).withFailMessage(dumpProbe.getStderr()).isZero();
            String base = "/api/databases/" + databaseId + "/protection";
            var policy =
                    java.util.Map.of("enabled", true, "intervalSeconds", 3600, "retentionDays", 7);
            platform.request("PUT", base + "/policy", policy, 200);
            com.fasterxml.jackson.databind.JsonNode artifact = null;
            for (int i = 0; i < 100; i++) {
                var rows = platform.request("GET", base + "/artifacts", null, 200);
                if (!rows.isEmpty() && "AVAILABLE".equals(rows.get(0).path("state").asText())) {
                    artifact = rows.get(0);
                    break;
                }
                Thread.sleep(1000);
            }
            assertThat(artifact)
                    .withFailMessage(platform.api.getLogs() + platform.agent.getLogs())
                    .isNotNull();
            assertThat(artifact.path("scope").asText()).isEqualTo("SCHEMA");
            assertThat(artifact.path("version").asText()).isEqualTo("8.4.13");
            assertThat(artifact.path("sourceUuid").asText())
                    .isEqualTo(instance.path("serverUuid").asText());
            assertThat(artifact.path("archiveId").asText()).startsWith("archive-");
            var firstPolicy = platform.request("GET", base + "/policy", null, 200);
            platform.request("PUT", base + "/policy", policy, 200);
            Thread.sleep(1500);
            assertThat(platform.request("GET", base + "/policy", null, 200).path("lastJobId"))
                    .isEqualTo(firstPolicy.path("lastJobId"));
            var original =
                    platform.agent.execInContainer(
                            "docker",
                            "exec",
                            "fleetops-db-" + id,
                            "sh",
                            "-c",
                            "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -N -e 'SELECT"
                                    + " SUM(quantity) FROM orders.stock'");
            assertThat(original.getExitCode()).isZero();
            assertThat(original.getStdout().trim()).isEqualTo("10");
            // 성공한 첫 수집 이후 거래를 추가하고 확정점 게시를 기다린다.
            sourceSql(platform, id, "INSERT INTO orders.stock VALUES(2,20)");
            long initialPosition = artifact.path("confirmedPosition").asLong();
            for (int i = 0; i < 60; i++) {
                var current = platform.request("GET", base + "/artifacts", null, 200).get(0);
                if (current.path("confirmedPosition").asLong() > initialPosition) {
                    artifact = current;
                    break;
                }
                Thread.sleep(1000);
            }
            assertThat(artifact.path("confirmedPosition").asLong()).isGreaterThan(initialPosition);
            String target = artifact.path("confirmedAt").asText();
            sourceSql(platform, id, "INSERT INTO orders.stock VALUES(3,30)");
            assertThat(
                            platform.agent
                                    .execInContainer("docker", "stop", "fleetops-db-" + id)
                                    .getExitCode())
                    .isZero();
            Thread.sleep(12000);
            var offlineArtifact = platform.request("GET", base + "/artifacts", null, 200).get(0);
            assertThat(offlineArtifact.path("state").asText()).isEqualTo("AVAILABLE");
            String recovery = "/api/v1/database-instances/" + databaseId + "/recoveries";
            var input = new java.util.LinkedHashMap<String, Object>();
            input.put("purpose", "INSPECT");
            input.put("incidentAt", target);
            input.put("requestId", "");
            input.put("excludedTransactions", java.util.List.of());
            var preparation = platform.request("POST", recovery + "/preview", input, 200);
            var prepared =
                    awaitStatus(
                            platform,
                            recovery
                                    + "/preparations/"
                                    + preparation.path("preparationId").asLong(),
                            "SUCCEEDED");
            input.put("approvalToken", prepared.path("result").path("approvalToken").asText());
            var run = platform.request("POST", recovery, input, 200);
            long runId = run.path("id").asLong();
            var started = platform.request("POST", recovery + "/" + runId + "/execute", null, 200);
            platform.resources.add(started.path("candidateId").asText());
            var restored = awaitStatus(platform, recovery + "/" + runId, "PASSED");
            String candidate = restored.path("candidateId").asText();

            var sum =
                    platform.agent.execInContainer(
                            "docker",
                            "exec",
                            "fleetops-recovery-" + candidate,
                            "mysql",
                            "-uroot",
                            "-N",
                            "-e",
                            "SELECT SUM(quantity) FROM orders.stock");
            assertThat(sum.getExitCode()).isZero();
            assertThat(sum.getStdout().trim()).isEqualTo("30");
            // 대기 시간을 줄이기 위해 테스트 메타데이터의 생성 시각만 만료시킨다.
            try (var connection =
                            java.sql.DriverManager.getConnection(
                                    platform.metadata.getJdbcUrl(),
                                    platform.metadata.getUsername(),
                                    platform.metadata.getPassword());
                    var statement = connection.createStatement()) {
                statement.executeUpdate(
                        "UPDATE backup_artifact SET created_at=DATE_SUB(NOW(),INTERVAL 8 DAY) WHERE"
                                + " id="
                                + artifact.path("id").asLong());
            }
            String retirement = base + "/artifacts/" + artifact.path("id").asLong() + "/retire";
            var retireInput = java.util.Map.of("requestId", java.util.UUID.randomUUID().toString());
            platform.request("POST", retirement, retireInput, 409);
            platform.request("POST", recovery + "/" + runId + "/release-artifacts", null, 200);
            platform.request("POST", recovery + "/" + runId + "/retry", null, 409);
            var retire = platform.request("POST", retirement, retireInput, 200);
            assertThat(platform.request("POST", retirement, retireInput, 200).path("jobId"))
                    .isEqualTo(retire.path("jobId"));
            boolean deleted = false;
            for (int i = 0; i < 40; i++) {
                if ("DELETED"
                        .equals(
                                platform.request("GET", base + "/artifacts", null, 200)
                                        .get(0)
                                        .path("state")
                                        .asText())) {
                    deleted = true;
                    break;
                }
                Thread.sleep(1000);
            }
            assertThat(deleted).isTrue();
            // 백업 파일 정리와 복구본·이력 수명은 다르다.
            assertThat(
                            platform.agent
                                    .execInContainer(
                                            "docker", "inspect", "fleetops-recovery-" + candidate)
                                    .getExitCode())
                    .isZero();
            assertThat(
                            platform.request("GET", recovery + "/" + runId, null, 200)
                                    .path("status")
                                    .asText())
                    .isEqualTo("PASSED");
            Files.createDirectories(Path.of("build/reports/platform"));
            Files.writeString(
                    Path.of("build/reports/platform/protection-api.json"),
                    platform.json
                            .writerWithDefaultPrettyPrinter()
                            .writeValueAsString(
                                    java.util.Map.of(
                                            "policy",
                                            firstPolicy,
                                            "artifact",
                                            artifact,
                                            "originalInitialSum",
                                            10,
                                            "recovery",
                                            restored,
                                            "restoredSum",
                                            30,
                                            "retirement",
                                            retire,
                                            "afterDeletion",
                                            platform.request("GET", base + "/artifacts", null, 200),
                                            "offlineArtifact",
                                            offlineArtifact)));
        } finally {
            if (platform.api != null && platform.api.isRunning())
                Files.writeString(
                        Path.of("build/reports/platform/protection-api.log"),
                        platform.api.getLogs());
            if (platform.agent != null && platform.agent.isRunning())
                Files.writeString(
                        Path.of("build/reports/platform/protection-agent.log"),
                        platform.agent.getLogs());
            platform.stopPlatform();
        }
    }

    private static void sourceSql(ProvisioningAcceptanceTest p, String id, String sql)
            throws Exception {
        var result =
                p.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + id,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e "
                                + "'"
                                + sql
                                + "'");
        assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    }

    private static com.fasterxml.jackson.databind.JsonNode awaitStatus(
            ProvisioningAcceptanceTest p, String path, String expected) throws Exception {
        for (int i = 0; i < 100; i++) {
            var value = p.request("GET", path, null, 200);
            String status = value.path("status").asText();
            if (status.equals(expected)) return value;
            if (java.util.Set.of(
                            "FAILED", "EXECUTION_FAILED", "DATA_FAILED", "CHECK_ERROR", "STALE")
                    .contains(status)) throw new AssertionError(value.toString());
            Thread.sleep(1000);
        }
        throw new AssertionError("상태 대기 시간 초과: " + p.request("GET", path, null, 200));
    }
}
