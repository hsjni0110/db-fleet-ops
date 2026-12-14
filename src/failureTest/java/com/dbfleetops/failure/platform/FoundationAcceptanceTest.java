package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;

@org.springframework.boot.test.context.SpringBootTest(
        webEnvironment =
                org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("platform-acceptance")
class FoundationAcceptanceTest {
    @org.springframework.boot.test.web.server.LocalServerPort int port;

    @org.springframework.beans.factory.annotation.Autowired
    com.dbfleetops.agent.application.AgentService agents;

    @org.springframework.beans.factory.annotation.Autowired
    com.dbfleetops.topology.application.TopologyService topology;

    @org.springframework.beans.factory.annotation.Autowired
    com.dbfleetops.database.infra.ManagedDatabaseRepository databases;

    @org.springframework.beans.factory.annotation.Autowired
    com.dbfleetops.database.infra.DatabaseCredentialRepository credentials;

    @org.springframework.beans.factory.annotation.Autowired
    com.dbfleetops.database.application.CredentialCipher cipher;

    @Test
    void observationContinuesDuringBackup() throws Exception {
        org.testcontainers.Testcontainers.exposeHostPorts(port);
        var identity =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "foundation", "host", "ip", "linux", "amd64", "test"));
        String hostId =
                topology.bindHost(
                        identity.agentId(),
                        identity.agentToken(),
                        "test-daemon-" + java.util.UUID.randomUUID());
        try (var network = Network.newNetwork();
                var mysql = new org.testcontainers.mysql.MySQLContainer("mysql:8.0.39");
                var agent = new GenericContainer<>("fleetops-foundation-agent:step01")) {
            mysql.withNetwork(network).withNetworkAliases("observed-db");
            mysql.start();
            try (var connection =
                            java.sql.DriverManager.getConnection(
                                    mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                    var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE monitor_fixture(id INT PRIMARY KEY)");
                statement.execute("INSERT INTO monitor_fixture VALUES(1)");
            }
            var db =
                    com.dbfleetops.database.domain.ManagedDatabase.register(
                            new com.dbfleetops.database.dto.RegisterManagedDatabaseRequest(
                                    "observed",
                                    "observed-db",
                                    3306,
                                    mysql.getDatabaseName(),
                                    com.dbfleetops.database.domain.DatabaseEngine.MYSQL,
                                    "test",
                                    null,
                                    null,
                                    null));
            db.assignAgent(identity.agentId());
            databases.save(db);
            credentials.save(
                    new com.dbfleetops.database.domain.DatabaseCredential(
                            db.getId(), mysql.getUsername(), cipher.encrypt(mysql.getPassword())));
            var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
            agent.withNetwork(network)
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
                    .withCommand("infinity")
                    .withCopyFileToContainer(
                            MountableFile.forHostPath("build/foundation-monitor.test", 0755),
                            "/tmp/monitor.test")
                    .withEnv("FOUNDATION_DOCKER", "true")
                    .withEnv("FOUNDATION_API", "http://host.testcontainers.internal:" + port)
                    .withEnv("FOUNDATION_IDENTITY", json.writeValueAsString(identity));
            agent.start();
            var result =
                    agent.execInContainer(
                            "/tmp/monitor.test",
                            "-test.v",
                            "-test.run",
                            "^TestFoundationObservationDuringBackup$",
                            "-test.timeout",
                            "40s");
            Files.createDirectories(Path.of("build/reports/platform"));
            Files.writeString(
                    Path.of("build/reports/platform/monitor.txt"),
                    result.getStdout() + result.getStderr());
            assertThat(result.getExitCode())
                    .withFailMessage(result.getStdout() + result.getStderr())
                    .isZero();
            var view = topology.view(db.getId());
            assertThat(view.status()).isEqualTo("UP");
            assertThat(view.ownership()).isEqualTo("EXTERNAL");
            assertThat(view.observerHostId()).isEqualTo(hostId);
            String instance = view.instanceId();
            var uri =
                    java.net.URI.create(
                            "http://localhost:"
                                    + port
                                    + "/api/v1/database-instances/"
                                    + db.getId()
                                    + "/topology");
            var response =
                    java.net.http.HttpClient.newHttpClient()
                            .send(
                                    java.net.http.HttpRequest.newBuilder(uri).GET().build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json.readTree(response.body()).path("status").asText()).isEqualTo("UP");
            Files.writeString(Path.of("build/reports/platform/topology-up.json"), response.body());
            Thread.sleep(16000);
            assertThat(topology.view(db.getId()).status()).isEqualTo("UNKNOWN");
            assertThat(topology.view(db.getId()).instanceId()).isEqualTo(instance);
            Files.writeString(
                    Path.of("build/reports/platform/topology-stale.json"),
                    json.writeValueAsString(topology.view(db.getId())));
        }
    }

    @Test
    void ownershipAndHostIdentityStayStable() {
        var a =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "a", "host", "ip", "linux", "arm64", "1"));
        var b =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "b", "host", "ip", "linux", "arm64", "1"));
        String daemon = "daemon-" + java.util.UUID.randomUUID();
        String host = topology.bindHost(a.agentId(), a.agentToken(), daemon);
        assertThat(topology.bindHost(a.agentId(), a.agentToken(), daemon)).isEqualTo(host);
        assertThatThrownBy(() -> topology.bindHost(b.agentId(), b.agentToken(), daemon))
                .hasMessageContaining("이미");
    }

    @Test
    void additiveMigrationPreservesExistingIdentifiers() throws Exception {
        try (var mysql = new org.testcontainers.mysql.MySQLContainer("mysql:8.0.39")) {
            mysql.start();
            try (var c =
                            java.sql.DriverManager.getConnection(
                                    mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                    var s = c.createStatement()) {
                s.execute(
                        "CREATE TABLE managed_database(id BIGINT PRIMARY KEY, host VARCHAR(255))");
                s.execute("INSERT INTO managed_database VALUES(71,'existing-db')");
                s.execute(
                        "CREATE TABLE preserved_history(id BIGINT PRIMARY KEY, database_id"
                                + " BIGINT)");
                s.execute("INSERT INTO preserved_history VALUES(91,71)");
                String sql =
                        Files.readString(Path.of("docs/migrations/001-platform-foundation.sql"))
                                .replaceAll("(?m)^--.*$", "");
                for (String command : sql.split(";")) if (!command.isBlank()) s.execute(command);
                s.execute(
                        "CREATE TABLE operation_task(id BIGINT PRIMARY KEY,task_type"
                            + " VARCHAR(255),status"
                            + " ENUM('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT'))");
                s.execute(
                        "CREATE TABLE operation_job(id BIGINT PRIMARY KEY,job_type VARCHAR(255))");
                s.execute("INSERT INTO operation_task VALUES(81,'MYSQL_LOGICAL_BACKUP','RUNNING')");
                s.execute("INSERT INTO operation_job VALUES(91,'BACKUP')");
                String safetySql =
                        Files.readString(Path.of("docs/migrations/002-operation-safety.sql"))
                                .replaceAll("(?m)^--.*$", "");
                for (String command : safetySql.split(";"))
                    if (!command.isBlank()) s.execute(command);
                s.execute("UPDATE operation_task SET status='RECONCILING' WHERE id=81");
                try (var r =
                        s.executeQuery(
                                "SELECT id,status,cancellation_requested FROM operation_task WHERE"
                                        + " id=81")) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(81);
                    assertThat(r.getString(2)).isEqualTo("RECONCILING");
                    assertThat(r.getBoolean(3)).isFalse();
                }
                String provisioningMigration =
                        Files.readString(Path.of("docs/migrations/003-instance-provisioning.sql"));
                for (String command : provisioningMigration.split(";"))
                    if (!command.isBlank()) s.execute(command);
                s.execute("CREATE TABLE recovery_run(id BIGINT PRIMARY KEY)");
                s.execute("INSERT INTO recovery_run VALUES(101)");
                String protectionMigration =
                        Files.readString(Path.of("docs/migrations/004-data-protection.sql"));
                for (String command : protectionMigration.split(";"))
                    if (!command.isBlank()) s.execute(command);
                String replicationMigration =
                        Files.readString(Path.of("docs/migrations/005-replica-lifecycle.sql"));
                for (String command : replicationMigration.split(";")) {
                    if (!command.isBlank()) s.execute(command);
                }
                s.execute("INSERT INTO operation_job(id,job_type) VALUES(92,'REPLICA_CREATE')");
                s.execute(
                        "INSERT INTO operation_task(id,task_type,status)"
                                + " VALUES(82,'MYSQL_REPLICA_CREATE','QUEUED')");
                try (var r =
                        s.executeQuery(
                                "SELECT artifacts_released FROM recovery_run WHERE id=101")) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getBoolean(1)).isFalse();
                }
                try (var r =
                        s.executeQuery(
                                "SELECT d.id,d.host,d.instance_id,h.id FROM managed_database d JOIN"
                                        + " preserved_history h ON d.id=h.database_id")) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(71);
                    assertThat(r.getString(2)).isEqualTo("existing-db");
                    assertThat(r.getString(3)).isNull();
                    assertThat(r.getLong(4)).isEqualTo(91);
                }
            }
        }
    }

    @Test
    void requiredDockerCannotSkip() {
        assertThat(DockerClientFactory.instance().isDockerAvailable()).as("Docker 필수").isTrue();
    }

    @Test
    void existingRecoverySurvivesRuntimeExtraction() throws Exception {
        assertThat(DockerClientFactory.instance().isDockerAvailable()).isTrue();
        try (var network = Network.newNetwork();
                var agent = new GenericContainer<>("fleetops-foundation-agent:step01")) {
            agent.withNetwork(network)
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
                    .withCommand("infinity")
                    .withFileSystemBind("/var/run/docker.sock", "/var/run/docker.sock")
                    .withCopyFileToContainer(
                            MountableFile.forHostPath("build/foundation-recovery.test", 0755),
                            "/tmp/foundation.test")
                    .withEnv("FOUNDATION_DOCKER", "true")
                    .withEnv("FOUNDATION_NETWORK", network.getId());
            agent.start();
            var result =
                    agent.execInContainer(
                            "/tmp/foundation.test",
                            "-test.v",
                            "-test.run",
                            "^TestFoundationRecoveryIntegration$",
                            "-test.timeout",
                            "5m");
            Files.createDirectories(Path.of("build/reports/platform"));
            Files.writeString(
                    Path.of("build/reports/platform/recovery.txt"),
                    result.getStdout() + result.getStderr());
            assertThat(result.getExitCode())
                    .withFailMessage(result.getStdout() + result.getStderr())
                    .isZero();
            assertThat(result.getStdout())
                    .contains("restoredSum=30 restoredRows=2 originalRows=0")
                    .doesNotContain("SKIP");
        }
    }
}
