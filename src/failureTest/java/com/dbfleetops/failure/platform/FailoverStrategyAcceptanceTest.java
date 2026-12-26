package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Tag("platform-acceptance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FailoverStrategyAcceptanceTest {
    private final ProvisioningAcceptanceTest platform = new ProvisioningAcceptanceTest();
    private final String primary = UUID.randomUUID().toString();
    private final String replica = UUID.randomUUID().toString();
    private final String clusterId = UUID.randomUUID().toString();
    private int writePort;

    @BeforeAll
    void start() throws Exception {
        platform.platformProfile = "api";
        platform.startPlatform();
        platform.resources.add(primary);
        platform.resources.add(replica);
        platform.request("POST", "/api/instances", platform.input(primary), 202);
        platform.await(primary, "AVAILABLE");
        // seed 이전의 실제 커밋으로 사본 출처와 서비스 데이터 보존을 함께 확인한다.
        var setup =
                platform.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + primary,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'CREATE TABLE"
                            + " orders.strategy_commits(id INT PRIMARY KEY, amount INT NOT NULL);"
                            + " INSERT INTO orders.strategy_commits VALUES(1,700)'");
        assertThat(setup.getExitCode()).as(setup.getStderr()).isZero();
        String reader =
                platform.request(
                                "POST",
                                "/api/instance-credentials",
                                Map.of(
                                        "username",
                                        "strategy_reader",
                                        "password",
                                        "strategy-reader-password"),
                                200)
                        .path("credentialRef")
                        .asText();
        platform.request(
                "POST",
                "/api/clusters",
                Map.of(
                        "requestId", clusterId,
                        "primaryInstanceId", primary,
                        "readCredentialRef", reader,
                        "minimumReplicas", 1,
                        "maximumReplicas", 2),
                201);
        platform.request(
                "POST",
                "/api/clusters/" + clusterId + "/replicas",
                Map.of(
                        "requestId",
                        replica,
                        "targetHostId",
                        platform.host,
                        "sourceInstanceId",
                        primary,
                        "seedScope",
                        "INSTANCE_USER_DATA"),
                202);
        Instant deadline = Instant.now().plusSeconds(90);
        boolean eligible = false;
        while (Instant.now().isBefore(deadline)) {
            for (var candidate :
                    platform.request(
                            "GET", "/api/clusters/" + clusterId + "/replicas", null, 200)) {
                if (replica.equals(candidate.path("instanceId").asText())
                        && candidate.path("eligible").asBoolean()) eligible = true;
            }
            if (eligible) break;
            Thread.sleep(500);
        }
        assertThat(eligible).as("전체 seed·복제·읽기 경로가 준비된 후보").isTrue();
        writePort = cluster().path("writePort").asInt();
        awaitHealthy();
    }

    @Test
    void killedPrimaryRequiresExplicitBestEffortPolicyBeforeServiceCanResume() throws Exception {
        var initial = status().path("policy");
        assertThat(initial.path("strategy").asText()).isEqualTo("LOSSLESS");
        var lossless = configure("LOSSLESS", false, initial.path("version").asLong(), 200);
        awaitHealthy();
        assertThat(
                        platform.agent
                                .execInContainer("docker", "kill", "fleetops-db-" + primary)
                                .getExitCode())
                .isZero();
        var blocked = awaitTransition("LOSSLESS", "BLOCKED");
        assertThat(blocked.path("serviceRestored").asBoolean()).isFalse();
        assertThat(blocked.path("serviceRestoredAt").isNull()).isTrue();
        assertThat(blocked.path("policyVersion").asLong())
                .isEqualTo(lossless.path("version").asLong());
        assertThat(cluster().path("primaryInstanceId").asText()).isEqualTo(primary);

        // 동의 없는 저장과 오래된 정책 저장은 종료된 원본의 승격 권한이 될 수 없다.
        configure("BEST_EFFORT", false, lossless.path("version").asLong(), 400);
        assertThat(status().path("policy").path("version")).isEqualTo(lossless.path("version"));
        var bestEffort = configure("BEST_EFFORT", true, lossless.path("version").asLong(), 200);
        assertThat(bestEffort.path("strategy").asText()).isEqualTo("BEST_EFFORT");
        assertThat(bestEffort.path("dataLossAccepted").asBoolean()).isTrue();
        configure("LOSSLESS", false, lossless.path("version").asLong(), 409);

        // 원본을 다시 시작하지 않고 동일 장애에 새 정책을 적용한다.
        var restored = awaitTransition("BEST_EFFORT", "SERVICE_RESTORED");
        assertThat(restored.path("jobId")).isNotEqualTo(blocked.path("jobId"));
        assertThat(restored.path("policyVersion")).isEqualTo(bestEffort.path("version"));
        assertThat(restored.path("dataLossAccepted").asBoolean()).isTrue();
        assertThat(restored.path("serviceRestored").asBoolean()).isTrue();
        assertThat(restored.path("targetInstanceId").asText()).isEqualTo(replica);
        assertThat(cluster().path("primaryInstanceId").asText()).isEqualTo(replica);
        var history = status().path("transitions");
        assertThat(history.size()).as("정책 변경 전후의 두 전환 이력").isEqualTo(2);
        for (var previous : history) {
            if (blocked.path("id").equals(previous.path("id"))) {
                assertThat(previous.path("strategy").asText()).isEqualTo("LOSSLESS");
                assertThat(previous.path("policyVersion")).isEqualTo(lossless.path("version"));
                assertThat(previous.path("state").asText()).isEqualTo("BLOCKED");
            }
        }
        var evidence = platform.json.readTree(restored.path("evidenceJson").asText());
        assertThat(evidence.path("strategy").asText()).isEqualTo("BEST_EFFORT");
        assertThat(evidence.path("dataLossPossible").asBoolean()).isTrue();
        assertThat(evidence.path("fenced").asBoolean()).isTrue();
        assertThat(evidence.path("wholeSeedVerified").asBoolean()).isTrue();
        assertThat(evidence.path("candidateSetVerified").asBoolean()).isTrue();
        assertThat(evidence.path("relayLogApplied").asBoolean()).isTrue();
        assertThat(evidence.path("finalGtid").asText()).isEmpty();
        assertThat(evidence.path("finalGtidIncluded").asBoolean()).isFalse();
        assertThat(evidence.path("errantFree").asBoolean()).isFalse();
        var fenced =
                platform.agent.execInContainer(
                        "docker",
                        "inspect",
                        "--format",
                        "{{.State.Running}} {{.HostConfig.RestartPolicy.Name}}",
                        "fleetops-db-" + primary);
        assertThat(fenced.getExitCode()).isZero();
        assertThat(fenced.getStdout().trim()).isEqualTo("false no");
        try (var connection = connect();
                var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            assertThat(sql.executeUpdate("INSERT INTO strategy_commits VALUES(2,900)"))
                    .isEqualTo(1);
            connection.commit();
        }
        // 독립 서비스 연결로 실제 커밋과 승격된 서버 신원을 확인한다.
        try (var connection = connect();
                var sql = connection.createStatement();
                var rows =
                        sql.executeQuery(
                                "SELECT SUM(amount), @@server_uuid FROM strategy_commits")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1600);
            assertThat(rows.getString(2)).isEqualTo(restored.path("targetUuid").asText());
        }
        var directory = Path.of("build/reports/platform/failover-strategy", clusterId);
        Files.createDirectories(directory);
        Files.writeString(
                directory.resolve("result.json"),
                platform.json
                        .writerWithDefaultPrettyPrinter()
                        .writeValueAsString(
                                Map.of(
                                        "lossless",
                                        blocked,
                                        "bestEffort",
                                        restored,
                                        "policy",
                                        bestEffort,
                                        "fencing",
                                        fenced.getStdout().trim(),
                                        "serviceCommitVerified",
                                        true)));
    }

    @Test
    void bestEffortFailureAndReconciliationProofUsesRealMysql() throws Exception {
        platform.agent.copyFileToContainer(
                org.testcontainers.utility.MountableFile.forHostPath(
                        "build/replication.test", 0755),
                "/tmp/replication.test");
        // 각 Go fixture가 별도 컨테이너를 생성하며 운영 중인 수용 클러스터를 변경하지 않는다.
        var result =
                platform.agent.execInContainer(
                        "env",
                        "FOUNDATION_DOCKER=true",
                        "FOUNDATION_NETWORK=" + platform.network.getId(),
                        "/tmp/replication.test",
                        "-test.v",
                        "-test.run",
                        "^Test(StoppedPrimaryBestEffortPromotesAndReconciles|BestEffortGTIDProofRejectsKnownErrantUUID|BestEffortFenceRequiresStoppedSourceAndRestartDisabled)$",
                        "-test.timeout",
                        "4m");
        var directory = Path.of("build/reports/platform/failover-strategy", clusterId);
        Files.createDirectories(directory);
        Files.writeString(
                directory.resolve("native-best-effort.txt"),
                result.getStdout() + result.getStderr());
        assertThat(result.getExitCode())
                .withFailMessage(result.getStdout() + result.getStderr())
                .isZero();
        assertThat(result.getStdout())
                .contains("--- PASS: TestStoppedPrimaryBestEffortPromotesAndReconciles")
                .contains("--- PASS: TestBestEffortGTIDProofRejectsKnownErrantUUID")
                .contains("--- PASS: TestBestEffortFenceRequiresStoppedSourceAndRestartDisabled")
                .doesNotContain("SKIP");
    }

    private JsonNode configure(String strategy, boolean accepted, long version, int expected)
            throws Exception {
        return platform.request(
                "PUT",
                "/api/clusters/" + clusterId + "/ha-policy",
                Map.of(
                        "enabled",
                        true,
                        "strategy",
                        strategy,
                        "dataLossAccepted",
                        accepted,
                        "expectedPolicyVersion",
                        version),
                expected);
    }

    private JsonNode awaitTransition(String strategy, String state) throws Exception {
        Instant deadline = Instant.now().plusSeconds(60);
        JsonNode latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = status();
            for (var transition : latest.path("transitions")) {
                if (strategy.equals(transition.path("strategy").asText())
                        && state.equals(transition.path("state").asText())) return transition;
            }
            Thread.sleep(500);
        }
        var directory = Path.of("build/reports/platform/failover-strategy", clusterId);
        Files.createDirectories(directory);
        Files.writeString(
                directory.resolve("failed-status.json"),
                platform.json.writerWithDefaultPrettyPrinter().writeValueAsString(latest));
        throw new AssertionError(
                "전환 "
                        + strategy
                        + " / "
                        + state
                        + " 미도달: "
                        + latest.path("transitions")
                        + "; 전체 관측: "
                        + directory.resolve("failed-status.json"));
    }

    private void awaitHealthy() throws Exception {
        Instant deadline = Instant.now().plusSeconds(30);
        JsonNode latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = status();
            if ("HEALTHY".equals(latest.path("assessment").path("state").asText())) return;
            Thread.sleep(500);
        }
        throw new AssertionError("장애 주입 전 실제 정상 관측 미도달: " + latest);
    }

    private JsonNode status() throws Exception {
        return platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
    }

    private JsonNode cluster() throws Exception {
        return platform.request("GET", "/api/clusters/" + clusterId, null, 200);
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:"
                        + writePort
                        + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=1000&socketTimeout=3000",
                "orders_app",
                "service-test-password");
    }

    @AfterAll
    void stop() throws Exception {
        try {
            if (platform.agent != null && platform.agent.isRunning()) {
                if (platform.api != null && platform.api.isRunning()) {
                    for (var candidate :
                            platform.request(
                                    "GET", "/api/clusters/" + clusterId + "/replicas", null, 200)) {
                        String id = candidate.path("instanceId").asText();
                        if (!platform.resources.contains(id)) platform.resources.add(id);
                    }
                    var directory = Path.of("build/reports/platform/failover-strategy", clusterId);
                    Files.createDirectories(directory);
                    Files.writeString(directory.resolve("api.log"), platform.api.getLogs());
                    Files.writeString(directory.resolve("agent.log"), platform.agent.getLogs());
                    // 정리 중 후속 보호 작업이 새 컨테이너를 만들지 않도록 작업자를 먼저 멈춘다.
                    platform.api.stop();
                }
                platform.agent.execInContainer("docker", "rm", "-f", "fleetops-proxy-" + clusterId);
            }
        } finally {
            platform.stopPlatform();
        }
    }
}
