package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

@Tag("platform-acceptance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProvisioningAcceptanceTest {
    String platformProfile = "worker";
    boolean separateWorker;
    GenericContainer<?> worker;
    String encryptionKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    Path restoredAgentArchive;
    Path requestTrace;
    Network network;
    org.testcontainers.mysql.MySQLContainer metadata;
    GenericContainer<?> api, agent;
    final ObjectMapper json = new ObjectMapper();
    String base, host, credential;
    final List<String> resources = new ArrayList<>();

    @BeforeAll
    void startPlatform() throws Exception {
        network = Network.newNetwork();
        metadata = new org.testcontainers.mysql.MySQLContainer("mysql:8.0.39");
        metadata.withNetwork(network).withNetworkAliases("metadata");
        metadata.start();
        startApi();
        if (separateWorker) {
            worker = applicationContainer("worker", true, "fleetops-worker");
            worker.start();
        }
        startAgent();
        for (int i = 0; i < 50; i++) {
            var hosts = request("GET", "/api/instance-hosts", null, 200);
            if (hosts.size() > 0) {
                host = hosts.get(0).path("hostId").asText();
                break;
            }
            Thread.sleep(200);
        }
        assertThat(host).isNotNull();
        request(
                "PUT",
                "/api/v1/hosts/" + host + "/budget",
                Map.of("cpu", 4, "memoryBytes", 4294967296L, "storageBytes", 42949672960L),
                200);
        credential =
                request(
                                "POST",
                                "/api/instance-credentials",
                                Map.of(
                                        "username",
                                        "orders_app",
                                        "password",
                                        "service-test-password"),
                                200)
                        .path("credentialRef")
                        .asText();
    }

    void startApi() {
        api = applicationContainer(platformProfile, !separateWorker, "fleetops-api");
        api.start();
        base = "http://" + api.getHost() + ":" + api.getMappedPort(8080);
    }

    private GenericContainer<?> applicationContainer(
            String profile, boolean workerEnabled, String alias) {
        var container = new GenericContainer<>("eclipse-temurin:21-jre");
        container
                .withNetwork(network)
                .withNetworkAliases(alias)
                .withExposedPorts(8080)
                .withCopyFileToContainer(
                        MountableFile.forHostPath("build/libs/db-fleetops-0.0.1-SNAPSHOT.jar"),
                        "/app.jar")
                .withEnv("SPRING_PROFILES_ACTIVE", profile)
                .withEnv("DB_FLEETOPS_WORKER_ENABLED", Boolean.toString(workerEnabled))
                .withEnv("DB_FLEETOPS_BACKUP_POLICY_POLL_MS", "1000")
                .withEnv("DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY", encryptionKey)
                .withEnv(
                        "DB_FLEETOPS_DATASOURCE_URL",
                        "jdbc:mysql://metadata:3306/"
                                + metadata.getDatabaseName()
                                + "?allowPublicKeyRetrieval=true&useSSL=false")
                .withEnv("DB_FLEETOPS_DATASOURCE_DRIVER", "com.mysql.cj.jdbc.Driver")
                .withEnv("DB_FLEETOPS_HIBERNATE_DIALECT", "org.hibernate.dialect.MySQLDialect")
                .withEnv("DB_FLEETOPS_DATASOURCE_USERNAME", metadata.getUsername())
                .withEnv("DB_FLEETOPS_DATASOURCE_PASSWORD", metadata.getPassword())
                .withEnv("DB_FLEETOPS_WORKER_ACQUISITION_INTERVAL_MS", "300")
                .withCommand("java", "-jar", "/app.jar")
                .waitingFor(
                        Wait.forHttp("/actuator/health")
                                .forStatusCode(200)
                                .withStartupTimeout(Duration.ofMinutes(2)));
        return container;
    }

    void startAgent() {
        agent = new GenericContainer<>("fleetops-foundation-agent:step01");
        agent.withNetwork(network)
                .withFileSystemBind("/var/run/docker.sock", "/var/run/docker.sock")
                .withEnv("CONTROL_PLANE_URL", "http://fleetops-api:8080")
                .withEnv("MANAGED_DOCKER_NETWORK", network.getId())
                .withEnv("POLL_INTERVAL_SECONDS", "1")
                .withEnv("HEARTBEAT_INTERVAL_SECONDS", "2");
        if (restoredAgentArchive != null) {
            agent.withCopyFileToContainer(
                            MountableFile.forHostPath(restoredAgentArchive), "/tmp/state.tar")
                    .withCreateContainerCmdModifier(
                            command ->
                                    command.withEntrypoint(
                                            "sh",
                                            "-c",
                                            "tar -xf /tmp/state.tar -C /var/lib && rm"
                                                + " /tmp/state.tar && exec /app/db-fleet-agent"));
        }
        agent.start();
    }

    JsonNode request(String method, String path, Object body, int expected) throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else
            builder.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response =
                HttpClient.newHttpClient()
                        .send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (requestTrace != null) {
            Files.createDirectories(requestTrace.getParent());
            // 요청 본문에는 자격 증명이 있으므로 경로·상태·식별자만 기록한다.
            var trace = new LinkedHashMap<String, Object>();
            trace.put("at", Instant.now().toString());
            trace.put("method", method);
            trace.put("path", path);
            trace.put("status", response.statusCode());
            if (!response.body().isBlank()) {
                var value = json.readTree(response.body());
                for (String field :
                        List.of(
                                "id",
                                "jobId",
                                "databaseId",
                                "instanceId",
                                "candidateId",
                                "preparationId"))
                    if (value.hasNonNull(field)) trace.put(field, value.get(field));
            }
            Files.writeString(
                    requestTrace,
                    json.writeValueAsString(trace) + "\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
        assertThat(response.statusCode())
                .as(method + " " + path + ": " + response.body())
                .isEqualTo(expected);
        return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }

    Map<String, String> input(String id) {
        return Map.of(
                "requestId",
                id,
                "hostId",
                host,
                "profileId",
                "mysql-8.4.13",
                "databaseName",
                "orders",
                "credentialRef",
                credential);
    }

    JsonNode await(String id, String state) throws Exception {
        for (int i = 0; i < 120; i++) {
            var value = request("GET", "/api/instances/" + id, null, 200);
            if (value.path("state").asText().equals(state)) return value;
            if (value.path("state").asText().equals("QUARANTINED") && !state.equals("QUARANTINED"))
                throw new AssertionError(value.toString() + "\n" + agent.getLogs());
            Thread.sleep(1000);
        }
        throw new AssertionError(
                "상태 전이 시간 초과: " + request("GET", "/api/instances/" + id, null, 200));
    }

    @Test
    @Order(1)
    void createdDatabaseAcceptsRealTrafficAndRetirementKeepsVolume() throws Exception {
        String id = UUID.randomUUID().toString();
        resources.add(id);
        long start = System.nanoTime();
        var submitted = request("POST", "/api/instances", input(id), 202);
        assertThat(submitted.path("state").asText()).isEqualTo("PROVISIONING");
        var again = request("POST", "/api/instances", input(id), 202);
        assertThat(again.path("jobId")).isEqualTo(submitted.path("jobId"));
        var ready = await(id, "AVAILABLE");
        long provisioningMillis = (System.nanoTime() - start) / 1000000;
        assertThat(ready.path("serverUuid").asText()).isNotBlank();
        assertThat(ready.path("volumeId").asText()).isEqualTo(id);
        // 서비스 권한으로 테이블 생성은 불가하므로 테스트 fixture만 내부 root 연결에서 만든다.
        var setup =
                agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + id,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'CREATE TABLE"
                                + " orders.traffic(id INT PRIMARY KEY, value INT)'");
        assertThat(setup.getExitCode()).isZero();
        try (var c =
                        java.sql.DriverManager.getConnection(
                                "jdbc:mysql://127.0.0.1:"
                                        + ready.path("publishedPort").asInt()
                                        + "/orders?allowPublicKeyRetrieval=true&useSSL=false",
                                "orders_app",
                                "service-test-password");
                var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO traffic VALUES(1,37)");
            try (var rows = s.executeQuery("SELECT value FROM traffic WHERE id=1")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(37);
            }
            assertThatThrownBy(() -> s.executeQuery("SELECT * FROM mysql.user"))
                    .isInstanceOf(java.sql.SQLException.class);
        }
        long db = ready.path("databaseId").asLong();
        var health =
                request(
                        "POST",
                        "/api/v1/database-instances/" + db + "/health-checks",
                        Map.of(),
                        200);
        assertThat(health.path("connectionSuccess").asBoolean()).isTrue();
        assertThat(health.path("status").asText()).isEqualTo("HEALTHY");
        var observation =
                request("GET", "/api/v1/database-instances/" + db + "/topology", null, 200);
        assertThat(observation.path("ownership").asText()).isEqualTo("FLEETOPS_MANAGED");
        try (var connection =
                        java.sql.DriverManager.getConnection(
                                metadata.getJdbcUrl(),
                                metadata.getUsername(),
                                metadata.getPassword());
                var statement =
                        connection.prepareStatement(
                                "INSERT INTO"
                                    + " operation_reservation(command_id,host_id,target_id,kind,cpu,memory_bytes,storage_bytes,retained,uncertain)"
                                    + " VALUES(?,?,?,'BACKUP',0,0,0,false,false)")) {
            statement.setString(1, "acceptance-running-backup");
            statement.setString(2, host);
            statement.setString(3, id);
            statement.executeUpdate();
            request(
                    "POST",
                    "/api/instances/" + id + "/retire",
                    Map.of(
                            "requestId",
                            UUID.randomUUID().toString(),
                            "retainVolume",
                            true,
                            "expectedState",
                            "AVAILABLE"),
                    409);
            assertThat(
                            DockerClientFactory.instance()
                                    .client()
                                    .inspectContainerCmd("fleetops-db-" + id)
                                    .exec()
                                    .getState()
                                    .getRunning())
                    .isTrue();
            try (var cleanup = connection.createStatement()) {
                cleanup.executeUpdate(
                        "DELETE FROM operation_reservation WHERE"
                                + " command_id='acceptance-running-backup'");
            }
        }
        var version =
                request(
                        "GET",
                        "/api/v1/database-instances/" + db + "/diagnostics/version",
                        null,
                        200);
        assertThat(version.toString()).contains("8.4.13");
        var registered =
                request(
                        "POST",
                        "/api/v1/database-instances",
                        Map.of(
                                "name",
                                "existing-registration",
                                "host",
                                ready.path("internalHost").asText(),
                                "port",
                                3306,
                                "databaseName",
                                "orders",
                                "engine",
                                "MYSQL",
                                "environment",
                                "test",
                                "username",
                                "orders_app",
                                "password",
                                "service-test-password"),
                        200);
        assertThat(registered.path("id").asLong()).isNotEqualTo(db);
        var profile =
                request(
                        "POST",
                        "/api/v1/configuration-profiles",
                        Map.of(
                                "profileName",
                                "provision-fixture",
                                "engineType",
                                "MYSQL",
                                "environment",
                                "test",
                                "versionRange",
                                "8.4",
                                "description",
                                "설정 회귀"),
                        201);
        long profileId = profile.path("profileId").asLong();
        request(
                "POST",
                "/api/v1/configuration-profiles/" + profileId + "/parameters",
                Map.of(
                        "parameterName",
                        "max_connections",
                        "expectedValue",
                        "152",
                        "valueType",
                        "NUMBER",
                        "required",
                        true,
                        "dynamic",
                        true,
                        "applyAllowed",
                        true,
                        "description",
                        "수용 테스트"),
                201);
        var configuration =
                request(
                        "POST",
                        "/api/v1/database-instances/" + db + "/operations/configuration-applies",
                        Map.of(
                                "profileId",
                                profileId,
                                "requestedBy",
                                "acceptance",
                                "reason",
                                "기존 설정 경로 검증",
                                "parameters",
                                List.of(
                                        Map.of(
                                                "parameterName",
                                                "max_connections",
                                                "targetValue",
                                                "152"))),
                        201);
        JsonNode configurationResult = null;
        for (int i = 0; i < 30; i++) {
            configurationResult =
                    request(
                            "GET",
                            "/api/v1/jobs/" + configuration.path("jobId").asLong(),
                            null,
                            200);
            if (!Set.of("QUEUED", "RUNNING").contains(configurationResult.path("status").asText()))
                break;
            Thread.sleep(1000);
        }
        assertThat(configurationResult.path("status").asText())
                .withFailMessage(configurationResult.toString())
                .isEqualTo("SUCCEEDED");
        Files.createDirectories(Path.of("build/reports/platform"));
        Files.writeString(
                Path.of("build/reports/platform/provisioning-existing-apis.json"),
                json.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(
                                Map.of(
                                        "registered",
                                        registered,
                                        "version",
                                        version,
                                        "configuration",
                                        configurationResult)));
        request(
                "POST",
                "/api/instances/" + id + "/retire",
                Map.of(
                        "requestId",
                        UUID.randomUUID().toString(),
                        "retainVolume",
                        true,
                        "expectedState",
                        "AVAILABLE"),
                202);
        var stopped = await(id, "STOPPED");
        var volume = agent.execInContainer("docker", "volume", "inspect", "fleetops-volume-" + id);
        assertThat(volume.getExitCode()).isZero();
        assertThat(agent.execInContainer("docker", "inspect", "fleetops-db-" + id).getExitCode())
                .isNotZero();
        Files.createDirectories(Path.of("build/reports/platform"));
        Files.writeString(
                Path.of("build/reports/platform/provisioning.json"),
                json.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(
                                Map.of(
                                        "submitted",
                                        submitted,
                                        "available",
                                        ready,
                                        "retired",
                                        stopped,
                                        "health",
                                        health,
                                        "observation",
                                        observation,
                                        "provisioningMillis",
                                        provisioningMillis,
                                        "elapsedMillis",
                                        (System.nanoTime() - start) / 1000000,
                                        "serviceReadValue",
                                        37,
                                        "volumeRetained",
                                        true)));
    }

    @Test
    @Order(2)
    void failedBootstrapRetainsOwnedEvidenceAndNeverDeletesExistingVolume() throws Exception {
        String id = UUID.randomUUID().toString();
        resources.add(id);
        assertThat(
                        agent.execInContainer("docker", "volume", "create", "fleetops-volume-" + id)
                                .getExitCode())
                .isZero();
        var first = request("POST", "/api/instances", input(id), 202);
        var failure = await(id, "QUARANTINED");
        assertThat(failure.path("volumeId").asText()).isEqualTo(id);
        var again = request("POST", "/api/instances", input(id), 202);
        assertThat(again.path("jobId")).isEqualTo(first.path("jobId"));
        assertThat(
                        agent.execInContainer(
                                        "docker", "volume", "inspect", "fleetops-volume-" + id)
                                .getExitCode())
                .isZero();
        assertThat(agent.execInContainer("docker", "inspect", "fleetops-db-" + id).getExitCode())
                .isNotZero();
        Files.writeString(
                Path.of("build/reports/platform/provisioning-failure.json"),
                failure.toPrettyString());
    }

    @Test
    @Order(3)
    void runningButUninitializedIsNotAvailable() throws Exception {
        agent.copyFileToContainer(
                MountableFile.forHostPath("build/provisioning.test", 0755),
                "/tmp/provisioning.test");
        var result =
                agent.execInContainer(
                        "env",
                        "FOUNDATION_DOCKER=true",
                        "FOUNDATION_NETWORK=" + network.getId(),
                        "/tmp/provisioning.test",
                        "-test.v",
                        "-test.run",
                        "^Test(RunningButUninitializedIsNotAvailable|FailedBootstrapRetainsOwnedEvidence)$",
                        "-test.timeout",
                        "3m");
        Files.writeString(
                Path.of("build/reports/platform/provisioning-gate.txt"),
                result.getStdout() + result.getStderr());
        assertThat(result.getExitCode())
                .withFailMessage(result.getStdout() + result.getStderr())
                .isZero();
        assertThat(result.getStdout())
                .contains(
                        "running-only=DENIED wrong-config=DENIED verified-sql=AVAILABLE",
                        "cancel-after-create=UNVERIFIED owned-runtime=retained"
                                + " owned-volume=retained");
    }

    @AfterAll
    void stopPlatform() throws Exception {
        if (api != null && api.isRunning()) {
            Files.createDirectories(Path.of("build/reports/platform"));
            Files.writeString(
                    Path.of("build/reports/platform/provisioning-api.log"), api.getLogs());
        }
        if (agent != null && agent.isRunning()) {
            Files.writeString(
                    Path.of("build/reports/platform/provisioning-agent.log"), agent.getLogs());
            for (String id : resources) {
                agent.execInContainer("docker", "rm", "-f", "fleetops-db-" + id);
                agent.execInContainer("docker", "rm", "-f", "fleetops-recovery-" + id);
                agent.execInContainer("docker", "volume", "rm", "fleetops-volume-" + id);
            }
            agent.close();
        }
        if (worker != null) {
            Files.writeString(
                    Path.of("build/reports/platform/provisioning-worker.log"), worker.getLogs());
            worker.close();
        }
        if (api != null) api.close();
        if (metadata != null) metadata.close();
        if (network != null) network.close();
    }
}
