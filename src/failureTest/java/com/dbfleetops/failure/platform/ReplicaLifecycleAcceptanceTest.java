package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Tag("platform-acceptance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReplicaLifecycleAcceptanceTest {
    private final ProvisioningAcceptanceTest platform = new ProvisioningAcceptanceTest();
    private String primaryId;
    private String clusterId;
    private String replicaId;

    @BeforeAll
    void start() throws Exception {
        platform.startPlatform();
        primaryId = UUID.randomUUID().toString();
        platform.resources.add(primaryId);
        platform.request("POST", "/api/instances", platform.input(primaryId), 202);
        platform.await(primaryId, "AVAILABLE");
        String readCredential =
                platform.request(
                                "POST",
                                "/api/instance-credentials",
                                Map.of(
                                        "username",
                                        "orders_reader",
                                        "password",
                                        "replica-read-test-password"),
                                200)
                        .path("credentialRef")
                        .asText();
        clusterId = UUID.randomUUID().toString();
        platform.request(
                "POST",
                "/api/clusters",
                Map.of(
                        "requestId",
                        clusterId,
                        "primaryInstanceId",
                        primaryId,
                        "readCredentialRef",
                        readCredential,
                        "minimumReplicas",
                        1,
                        "maximumReplicas",
                        4),
                201);
    }

    private Map<String, String> replicaInput(String id, String scope) {
        return Map.of(
                "requestId",
                id,
                "targetHostId",
                platform.host,
                "sourceInstanceId",
                primaryId,
                "seedScope",
                scope);
    }

    @Test
    @Order(1)
    void partialSchemaCannotSeedWholeInstance() throws Exception {
        String id = UUID.randomUUID().toString();
        platform.request(
                "POST",
                "/api/clusters/" + clusterId + "/replicas",
                replicaInput(id, "SCHEMA"),
                400);
        assertThat(
                        platform.agent
                                .execInContainer("docker", "inspect", "fleetops-db-" + id)
                                .getExitCode())
                .isNotZero();
        assertThat(platform.request("GET", "/api/clusters/" + clusterId + "/replicas", null, 200))
                .isEmpty();
    }

    @Test
    @Order(2)
    void lostCreateReplyKeepsOneReplica() throws Exception {
        replicaId = UUID.randomUUID().toString();
        platform.resources.add(replicaId);
        var first =
                platform.request(
                        "POST",
                        "/api/clusters/" + clusterId + "/replicas",
                        replicaInput(replicaId, "INSTANCE_USER_DATA"),
                        202);
        var replay =
                platform.request(
                        "POST",
                        "/api/clusters/" + clusterId + "/replicas",
                        replicaInput(replicaId, "INSTANCE_USER_DATA"),
                        202);
        assertThat(replay.path("jobId")).isEqualTo(first.path("jobId"));
        var ready = awaitReplica("READY");
        assertThat(ready.path("serverUuid").asText()).isNotBlank();
        assertThat(ready.path("eligible").asBoolean()).isTrue();
        assertThat(ready.path("routingState").asText()).isEqualTo("APPLIED");
        var after =
                platform.request(
                        "POST",
                        "/api/clusters/" + clusterId + "/replicas",
                        replicaInput(replicaId, "INSTANCE_USER_DATA"),
                        202);
        assertThat(after.path("serverUuid")).isEqualTo(ready.path("serverUuid"));
        assertThat(after.path("volumeId")).isEqualTo(ready.path("volumeId"));
        assertThat(after.path("jobId")).isEqualTo(first.path("jobId"));
        Files.createDirectories(Path.of("build/reports/platform"));
        Files.writeString(
                Path.of("build/reports/platform/replica-create.json"), ready.toPrettyString());
    }

    @Test
    @Order(3)
    void candidateMustBeCaughtUpAndReadOnly() throws Exception {
        var stopped =
                platform.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + replicaId,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'STOP REPLICA"
                                + " SQL_THREAD'");
        assertThat(stopped.getExitCode()).isZero();
        try {
            var excluded = awaitReplica("CATCHING_UP");
            assertThat(excluded.path("eligible").asBoolean()).isFalse();
            assertThat(excluded.path("observation").path("applierRunning").asBoolean()).isFalse();
            var cluster = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
            Thread.sleep(2000);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () ->
                                    java.sql.DriverManager.getConnection(
                                            "jdbc:mysql://127.0.0.1:"
                                                    + cluster.path("readPort").asInt()
                                                    + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=1000&socketTimeout=1000",
                                            "orders_reader",
                                            "replica-read-test-password"))
                    .isInstanceOf(java.sql.SQLException.class);
        } finally {
            assertThat(
                            platform.agent
                                    .execInContainer(
                                            "docker",
                                            "exec",
                                            "fleetops-db-" + replicaId,
                                            "sh",
                                            "-c",
                                            "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot"
                                                    + " -e 'START REPLICA SQL_THREAD'")
                                    .getExitCode())
                    .isZero();
        }
        awaitReplica("READY");
    }

    @Test
    @Order(4)
    void connectionsReachNewReplica() throws Exception {
        var cluster = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        int port = cluster.path("readPort").asInt();
        String uuid = awaitReplica("READY").path("serverUuid").asText();
        String observed = null;
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            try (var connection =
                            java.sql.DriverManager.getConnection(
                                    "jdbc:mysql://127.0.0.1:"
                                            + port
                                            + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=1000&socketTimeout=1000",
                                    "orders_reader",
                                    "replica-read-test-password");
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT @@server_uuid")) {
                rows.next();
                observed = rows.getString(1);
                break;
            } catch (java.sql.SQLException unavailable) {
                Thread.sleep(500);
            }
        }
        assertThat(observed).isEqualTo(uuid);
        String previousUuid = uuid;
        replicaId = UUID.randomUUID().toString();
        platform.resources.add(replicaId);
        platform.request(
                "POST",
                "/api/clusters/" + clusterId + "/replicas",
                replicaInput(replicaId, "INSTANCE_USER_DATA"),
                202);
        String newUuid = awaitReplica("READY").path("serverUuid").asText();
        Thread.sleep(2000);
        var observedCounts = new java.util.HashMap<String, Integer>();
        for (int attempt = 0; attempt < 20; attempt++) {
            try (var connection = readConnection(port);
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT @@server_uuid")) {
                rows.next();
                observedCounts.merge(rows.getString(1), 1, Integer::sum);
            }
        }
        assertThat(observedCounts.keySet()).containsExactlyInAnyOrder(previousUuid, newUuid);
        Files.writeString(
                Path.of("build/reports/platform/replica-read-distribution.json"),
                platform.json.writeValueAsString(observedCounts));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                java.sql.DriverManager.getConnection(
                                        "jdbc:mysql://127.0.0.1:"
                                                + port
                                                + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=1000&socketTimeout=1000",
                                        "orders_app",
                                        "service-test-password"))
                .isInstanceOf(java.sql.SQLException.class);
    }

    private java.sql.Connection readConnection(int port) throws Exception {
        return java.sql.DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:"
                        + port
                        + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=2000&socketTimeout=15000",
                "orders_reader",
                "replica-read-test-password");
    }

    @Test
    @Order(5)
    void longReadCancelsScaleDown() throws Exception {
        var before = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        String targetUuid = awaitReplica("READY").path("serverUuid").asText();
        java.sql.Connection held = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            var connection = readConnection(before.path("readPort").asInt());
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT @@server_uuid")) {
                rows.next();
                if (targetUuid.equals(rows.getString(1))) {
                    held = connection;
                    break;
                }
            }
            connection.close();
        }
        assertThat(held).isNotNull();
        try (var connection = held;
                var statement = connection.createStatement()) {
            var longRead =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> {
                                try (var rows = statement.executeQuery("SELECT SLEEP(8)")) {
                                    rows.next();
                                    return rows.getInt(1);
                                } catch (Exception failure) {
                                    throw new RuntimeException(failure);
                                }
                            });
            var retiring =
                    platform.request(
                            "POST",
                            "/api/clusters/" + clusterId + "/replicas/" + replicaId + "/retire",
                            Map.of(
                                    "requestId",
                                    UUID.randomUUID().toString(),
                                    "drainTimeoutSeconds",
                                    1),
                            202);
            JsonNode job = null;
            for (int attempt = 0; attempt < 20; attempt++) {
                job =
                        platform.request(
                                "GET",
                                "/api/v1/jobs/" + retiring.path("retireJobId").asLong(),
                                null,
                                200);
                if (job.path("status").asText().equals("FAILED")) break;
                Thread.sleep(250);
            }
            assertThat(job.path("resultCode").asText()).isEqualTo("READ_DRAIN_TIMEOUT");
            assertThat(longRead.get(12, java.util.concurrent.TimeUnit.SECONDS)).isZero();
        }
        var after = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        assertThat(after.path("targetReplicas")).isEqualTo(before.path("targetReplicas"));
        assertThat(after.path("minimumReplicas")).isEqualTo(before.path("minimumReplicas"));
        assertThat(
                        platform.agent
                                .execInContainer(
                                        "docker",
                                        "inspect",
                                        "-f",
                                        "{{.State.Running}}",
                                        "fleetops-db-" + replicaId)
                                .getStdout()
                                .trim())
                .isEqualTo("true");
        awaitReplica("READY");
    }

    @Test
    @Order(6)
    void proxyRestartRejectsReadsUntilReconciled() throws Exception {
        var cluster = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        var client = org.testcontainers.DockerClientFactory.instance().client();
        client.pauseContainerCmd(platform.agent.getContainerId()).exec();
        try {
            client.restartContainerCmd("fleetops-proxy-" + clusterId).exec();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> readConnection(cluster.path("readPort").asInt()))
                    .isInstanceOf(java.sql.SQLException.class);
        } finally {
            client.unpauseContainerCmd(platform.agent.getContainerId()).exec();
        }
        Instant deadline = Instant.now().plusSeconds(30);
        boolean connected = false;
        while (Instant.now().isBefore(deadline)) {
            try (var connection = readConnection(cluster.path("readPort").asInt())) {
                connected = connection.isValid(1);
                break;
            } catch (java.sql.SQLException unavailable) {
                Thread.sleep(500);
            }
        }
        assertThat(connected).isTrue();
    }

    @Test
    @Order(7)
    void drainedReplicaStopsButKeepsItsVolume() throws Exception {
        awaitReplica("READY");
        var before = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        platform.request(
                "POST",
                "/api/clusters/" + clusterId + "/replicas/" + replicaId + "/retire",
                Map.of("requestId", UUID.randomUUID().toString(), "drainTimeoutSeconds", 10),
                202);
        var stopped = awaitReplica("STOPPED");
        assertThat(stopped.path("eligible").asBoolean()).isFalse();
        var after = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        assertThat(after.path("targetReplicas").asInt())
                .isEqualTo(before.path("targetReplicas").asInt() - 1);
        assertThat(after.path("minimumReplicas")).isEqualTo(before.path("minimumReplicas"));
        assertThat(
                        platform.agent
                                .execInContainer("docker", "inspect", "fleetops-db-" + replicaId)
                                .getExitCode())
                .isNotZero();
        assertThat(
                        platform.agent
                                .execInContainer(
                                        "docker",
                                        "volume",
                                        "inspect",
                                        "fleetops-volume-" + replicaId)
                                .getExitCode())
                .isZero();
        Files.writeString(
                Path.of("build/reports/platform/replica-retired.json"), stopped.toPrettyString());
    }

    @Test
    @Order(8)
    void boundedSeedAndAbandonedLockUseRealMysql() throws Exception {
        platform.agent.copyFileToContainer(
                org.testcontainers.utility.MountableFile.forHostPath(
                        "build/replication.test", 0755),
                "/tmp/replication.test");
        var result =
                platform.agent.execInContainer(
                        "env",
                        "FOUNDATION_DOCKER=true",
                        "FOUNDATION_NETWORK=" + platform.network.getId(),
                        "/tmp/replication.test",
                        "-test.v",
                        "-test.run",
                        "^Test(WritePause|AbandonedPause|WholeInstanceSeed|PartialSchema|SeedRequires|IncompleteSeed|SeedRejects|HiddenSourceEvent)",
                        "-test.timeout",
                        "4m");
        Files.writeString(
                Path.of("build/reports/platform/replica-native-seed.txt"),
                result.getStdout() + result.getStderr());
        assertThat(result.getExitCode())
                .withFailMessage(result.getStdout() + result.getStderr())
                .isZero();
        assertThat(result.getStdout()).doesNotContain("SKIP");
    }

    private JsonNode awaitReplica(String state) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
        JsonNode current = null;
        while (Instant.now().isBefore(deadline)) {
            var rows =
                    platform.request("GET", "/api/clusters/" + clusterId + "/replicas", null, 200);
            for (var row : rows) {
                if (!replicaId.equals(row.path("instanceId").asText())) continue;
                current = row;
                if (state.equals(row.path("state").asText())) return row;
                if (row.path("state").asText().matches("BLOCKED|QUARANTINED")) {
                    throw new AssertionError(row + "\n" + platform.agent.getLogs());
                }
            }
            Thread.sleep(500);
        }
        throw new AssertionError(
                "Replica 상태 전이 시간 초과: " + current + "\n" + platform.agent.getLogs());
    }

    @AfterAll
    void stop() throws Exception {
        if (platform.agent != null && platform.agent.isRunning() && clusterId != null) {
            platform.agent.execInContainer("docker", "rm", "-f", "fleetops-proxy-" + clusterId);
        }
        platform.stopPlatform();
    }
}
