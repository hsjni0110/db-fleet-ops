package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;

/** 기존 실제 관측 HA 시나리오와 동일한 논리 DB에서 후속 보호·복구·정리를 잇는다. */
class PlatformLifecycleAcceptanceTest extends TransitionAcceptanceTest {
    private static final long GIBIBYTE = 1024L * 1024 * 1024;
    private static final Duration OPERATION_TIMEOUT = Duration.ofSeconds(120);
    private JsonNode restartRecovery;
    private JsonNode restartArtifact;

    PlatformLifecycleAcceptanceTest() {
        platform.encryptionKey =
                Base64.getEncoder().encodeToString(java.security.SecureRandom.getSeed(32));
        platform.requestTrace = evidenceDirectory.resolve("api-trace.jsonl");
    }

    @Test
    @Order(0)
    void provisionedAssetIsObservedAndDiagnosable() throws Exception {
        // 원본·전환 사본·격리 복구본을 모두 보존하는 전체 수용 환경의 명시 예산이다.
        platform.request(
                "PUT",
                "/api/v1/hosts/" + platform.host + "/budget",
                Map.of("cpu", 8, "memoryBytes", 8 * GIBIBYTE, "storageBytes", 128 * GIBIBYTE),
                200);
        var topology = platform.request("GET", databasePath() + "/topology", null, 200);
        assertThat(topology.path("status").asText()).isEqualTo("UP");
        assertThat(platform.request("GET", databasePath() + "/diagnostics/version", null, 200))
                .isNotNull();
        saveEvidence("initial-asset", Map.of("topology", topology, "databaseId", databaseId));
    }

    @Test
    @Order(10)
    void collectorRestartKeepsDurableBoundaryAndRestoresItsActualRows() throws Exception {
        var cluster = cluster();
        String source = cluster.path("primaryInstanceId").asText();
        var previous = awaitArtifact(source);
        try (var connection = connect(cluster.path("writePort").asInt());
                var sql = connection.createStatement()) {
            sql.executeUpdate("INSERT INTO orders.ha_commits VALUES(91,100)");
        }
        restartArtifact = awaitLogAdvance(source, previous);
        var approved = snapshot(cluster.path("writePort").asInt());
        String endpoint = restartArtifact.path("confirmedAt").asText();
        var docker = DockerClientFactory.instance().client();
        docker.stopContainerCmd(platform.agent.getContainerId()).withTimeout(20).exec();
        try {
            Thread.sleep(1100);
            try (var connection = connect(cluster.path("writePort").asInt());
                    var sql = connection.createStatement()) {
                sql.executeUpdate("INSERT INTO orders.ha_commits VALUES(92,200)");
            }
            var stopped = awaitArtifact(source);
            assertThat(stopped.path("confirmedPosition"))
                    .isEqualTo(restartArtifact.path("confirmedPosition"));
            assertThat(stopped.path("confirmedAt").asText()).isEqualTo(endpoint);
        } finally {
            docker.startContainerCmd(platform.agent.getContainerId()).exec();
        }
        awaitLogAdvance(source, restartArtifact);
        restartRecovery = restore(databaseId, endpoint);
        var actual =
                recoveryRows(
                        restartRecovery.path("candidateId").asText(),
                        "ha_commits",
                        "request_id,amount");
        assertThat(actual).isEqualTo(platform.json.valueToTree(approved.get("rows")));
        saveEvidence(
                "collector-restart",
                Map.of(
                        "artifact",
                        restartArtifact,
                        "recovery",
                        restartRecovery,
                        "before",
                        approved.get("rows"),
                        "after",
                        actual));
    }

    @Test
    @Order(11)
    void readReplicaCanBeAddedAfterPitrUsingTheSameLogicalAsset() throws Exception {
        var cluster = cluster();
        String replica = UUID.randomUUID().toString();
        platform.resources.add(replica);
        var started =
                platform.request(
                        "POST",
                        clusterPath() + "/replicas",
                        Map.of(
                                "requestId",
                                replica,
                                "targetHostId",
                                platform.host,
                                "sourceInstanceId",
                                cluster.path("primaryInstanceId").asText(),
                                "seedScope",
                                "INSTANCE_USER_DATA"),
                        202);
        String uuid = awaitEligible(replica).path("serverUuid").asText();
        boolean served = false;
        var readDeadline = Instant.now().plusSeconds(30);
        while (!served && Instant.now().isBefore(readDeadline)) {
            try (var connection =
                            connect(
                                    cluster.path("readPort").asInt(),
                                    "ha_reader",
                                    "ha-read-test-password");
                    var sql = connection.createStatement();
                    var result =
                            sql.executeQuery(
                                    "SELECT @@server_uuid, COUNT(*) FROM orders.ha_commits WHERE"
                                            + " request_id IN (1,4,91,92)")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(2)).isEqualTo(4);
                served = uuid.equals(result.getString(1));
            }
            if (!served) Thread.sleep(250);
        }
        assertThat(served).as("PITR 이후 추가한 사본이 실제 읽기를 처리").isTrue();
        assertThat(platform.request("GET", databasePath(), null, 200).path("id").asLong())
                .isEqualTo(databaseId);
        saveEvidence(
                "read-growth", Map.of("job", started, "newReplicaUuid", uuid, "served", served));
    }

    @Test
    @Order(12)
    void metadataAgentAndKeyRestoreRediscoverResourcesWithoutRepeatingCommands() throws Exception {
        assertThat(restartArtifact).as("수집기 재시작·끝점 복원 선행 조건").isNotNull();
        assertThat(restartRecovery).as("끝점의 실제 격리 복원이 성공해야 제어부 복원을 비교할 수 있음").isNotNull();
        var before = cluster();
        var rowsBefore = snapshot(before.path("writePort").asInt());
        var jobsBefore = platform.request("GET", "/api/v1/jobs", null, 200);
        var resourcesBefore = ownedContainers();
        // 보호 스케줄의 신규 실행과 복원 검증을 섞지 않는다. 기존 산출물은 보존한다.
        platform.request(
                "PUT",
                "/api/databases/" + databaseId + "/protection/policy",
                Map.of("enabled", false, "intervalSeconds", 3600, "retentionDays", 7),
                200);
        Path backup = Files.createTempDirectory("fleetops-step08-control-");
        Files.setPosixFilePermissions(
                backup, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        try {
            saveControlPlane(backup);
            restoreControlPlane(backup);
            awaitPrimaryObservation(before.path("primaryInstanceId").asText());
            assertThat(cluster().path("primaryInstanceId"))
                    .isEqualTo(before.path("primaryInstanceId"));
            assertThat(cluster().path("topologyVersion")).isEqualTo(before.path("topologyVersion"));
            assertThat(snapshot(before.path("writePort").asInt())).isEqualTo(rowsBefore);
            assertThat(ownedContainers()).isEqualTo(resourcesBefore);
            assertThat(platform.request("GET", "/api/v1/jobs", null, 200).size())
                    .isEqualTo(jobsBefore.size());
            assertThat(platform.request("GET", "/api/instance-hosts", null, 200).size())
                    .isEqualTo(1);
            // 암호화 키와 Agent 백업 파일이 함께 복원됐다는 증거로 격리 복구를 다시 수행한다.
            var recovered = restore(databaseId, restartArtifact.path("confirmedAt").asText());
            assertThat(
                            recoveryRows(
                                    recovered.path("candidateId").asText(),
                                    "ha_commits",
                                    "request_id,amount"))
                    .isEqualTo(
                            recoveryRows(
                                    restartRecovery.path("candidateId").asText(),
                                    "ha_commits",
                                    "request_id,amount"));
            platform.request(
                    "POST",
                    recoveryPath(databaseId)
                            + "/"
                            + recovered.path("id").asLong()
                            + "/release-artifacts",
                    null,
                    200);
            saveEvidence(
                    "control-restore",
                    Map.of(
                            "before",
                            before,
                            "after",
                            cluster(),
                            "sameDockerResources",
                            true,
                            "jobCountBefore",
                            jobsBefore.size(),
                            "recoveryId",
                            recovered.path("id")));
        } finally {
            platform.restoredAgentArchive = null;
            try (var files = Files.list(backup)) {
                for (var file : files.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(backup);
        }
    }

    @Test
    @Order(13)
    void externalDatabaseKeepsOwnershipAfterBackupAndIsolatedRecovery() throws Exception {
        try (var external =
                new org.testcontainers.mysql.MySQLContainer(
                        DockerImageName.parse(
                                        "mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
                                .asCompatibleSubstituteFor("mysql"))) {
            external.withNetwork(platform.network)
                    .withNetworkAliases("step08-external")
                    .withEnv("MYSQL_ROOT_HOST", "%")
                    .withCommand(
                            "--server-id=88",
                            "--log-bin=mysql-bin",
                            "--gtid-mode=ON",
                            "--enforce-gtid-consistency=ON");
            external.start();
            try (var connection =
                            DriverManager.getConnection(
                                    external.getJdbcUrl(),
                                    external.getUsername(),
                                    external.getPassword());
                    var sql = connection.createStatement()) {
                sql.execute("CREATE TABLE external_rows(id INT PRIMARY KEY, amount INT)");
                sql.execute("INSERT INTO external_rows VALUES(1,123)");
            }
            var host = platform.request("GET", "/api/instance-hosts", null, 200).get(0);
            var input = new LinkedHashMap<String, Object>();
            input.put("name", "Step08 external");
            input.put("host", "step08-external");
            input.put("port", 3306);
            input.put("databaseName", "test");
            input.put("engine", "MYSQL");
            input.put("environment", "TEST");
            input.put("username", "root");
            input.put("password", external.getPassword());
            input.put("assignedAgentId", host.path("agentId").asLong());
            var registered = platform.request("POST", "/api/v1/database-instances", input, 200);
            long externalId = registered.path("id").asLong();
            var deadline = Instant.now().plus(OPERATION_TIMEOUT);
            JsonNode topology = null;
            while (Instant.now().isBefore(deadline)) {
                topology =
                        platform.request(
                                "GET",
                                "/api/v1/database-instances/" + externalId + "/topology",
                                null,
                                200);
                if ("UP".equals(topology.path("status").asText())) break;
                Thread.sleep(500);
            }
            assertThat(topology.path("ownership").asText()).isEqualTo("EXTERNAL");
            platform.request(
                    "POST",
                    "/api/instances/" + topology.path("instanceId").asText() + "/retire",
                    Map.of(
                            "requestId",
                            UUID.randomUUID().toString(),
                            "retainVolume",
                            true,
                            "expectedState",
                            "AVAILABLE"),
                    409);
            platform.request(
                    "PUT",
                    "/api/databases/" + externalId + "/protection/policy",
                    Map.of("enabled", true, "intervalSeconds", 3600, "retentionDays", 7),
                    200);
            JsonNode artifact = null;
            deadline = Instant.now().plus(OPERATION_TIMEOUT);
            while (Instant.now().isBefore(deadline)) {
                for (var candidate :
                        platform.request(
                                "GET",
                                "/api/databases/" + externalId + "/protection/artifacts",
                                null,
                                200))
                    if ("AVAILABLE".equals(candidate.path("state").asText())) artifact = candidate;
                if (artifact != null) break;
                Thread.sleep(500);
            }
            if (artifact == null) {
                var policy =
                        platform.request(
                                "GET",
                                "/api/databases/" + externalId + "/protection/policy",
                                null,
                                200);
                var job =
                        platform.request(
                                "GET",
                                "/api/v1/jobs/" + policy.path("lastJobId").asLong(),
                                null,
                                200);
                throw new AssertionError("외부 DB 보호 준비 실패: " + job);
            }
            var recovery = restore(externalId, artifact.path("confirmedAt").asText());
            assertThat(
                            recoveryRows(
                                    recovery.path("candidateId").asText(),
                                    "external_rows",
                                    "id,amount"))
                    .isEqualTo(platform.json.readTree("[[1,123]]"));
            var after =
                    platform.request("GET", "/api/v1/database-instances/" + externalId, null, 200);
            assertThat(after.path("host")).isEqualTo(registered.path("host"));
            assertThat(after.path("port")).isEqualTo(registered.path("port"));
            assertThat(external.isRunning()).isTrue();
            var afterTopology =
                    platform.request(
                            "GET",
                            "/api/v1/database-instances/" + externalId + "/topology",
                            null,
                            200);
            assertThat(afterTopology.path("ownership").asText()).isEqualTo("EXTERNAL");
            assertThat(afterTopology.path("instanceId")).isEqualTo(topology.path("instanceId"));
            assertThat(afterTopology.path("serverUuid")).isEqualTo(topology.path("serverUuid"));
            saveEvidence(
                    "external",
                    Map.of(
                            "before",
                            registered,
                            "after",
                            after,
                            "topology",
                            topology,
                            "artifact",
                            artifact,
                            "afterTopology",
                            afterTopology,
                            "recoveryId",
                            recovery.path("id")));
            platform.request(
                    "PUT",
                    "/api/databases/" + externalId + "/protection/policy",
                    Map.of("enabled", false, "intervalSeconds", 3600, "retentionDays", 7),
                    200);
        }
    }

    @Test
    @Order(14)
    void referencedBackupIsRetainedUntilOperatorReleasesAndRequestsCleanup() throws Exception {
        assertThat(restartArtifact).as("정리할 검증된 백업이 있어야 함").isNotNull();
        assertThat(restartRecovery).as("참조 해제할 격리 복구가 있어야 함").isNotNull();
        long artifactId = restartArtifact.path("id").asLong();
        try (var connection =
                        DriverManager.getConnection(
                                platform.metadata.getJdbcUrl(),
                                platform.metadata.getUsername(),
                                platform.metadata.getPassword());
                var sql = connection.createStatement()) {
            // 일주일을 기다리는 대신 격리 테스트의 생성 시각만 과거로 옮긴다.
            sql.executeUpdate(
                    "UPDATE backup_artifact SET created_at=DATE_SUB(NOW(),INTERVAL 8 DAY) WHERE id="
                            + artifactId);
        }
        String retirePath =
                "/api/databases/" + databaseId + "/protection/artifacts/" + artifactId + "/retire";
        var request = Map.of("requestId", UUID.randomUUID().toString());
        platform.request("POST", retirePath, request, 409);
        platform.request(
                "POST",
                recoveryPath(databaseId)
                        + "/"
                        + restartRecovery.path("id").asLong()
                        + "/release-artifacts",
                null,
                200);
        var job = platform.request("POST", retirePath, request, 200);
        assertThat(platform.request("POST", retirePath, request, 200).path("jobId"))
                .isEqualTo(job.path("jobId"));
        var deadline = Instant.now().plus(OPERATION_TIMEOUT);
        boolean deleted = false;
        while (Instant.now().isBefore(deadline)) {
            for (var artifact :
                    platform.request(
                            "GET",
                            "/api/databases/" + databaseId + "/protection/artifacts",
                            null,
                            200))
                if (artifact.path("id").asLong() == artifactId
                        && "DELETED".equals(artifact.path("state").asText())) deleted = true;
            if (deleted) break;
            Thread.sleep(500);
        }
        assertThat(deleted).isTrue();
        assertThat(snapshot(cluster().path("writePort").asInt()).get("rows")).isNotNull();
        saveEvidence("retention", Map.of("artifactId", artifactId, "job", job, "deleted", true));
    }

    @Test
    @Order(15)
    void evidenceCanBeRecomputedWithoutControllerState() throws Exception {
        var collect =
                new ProcessBuilder(
                                "python3",
                                "scripts/platform/run_acceptance.py",
                                "collect",
                                "--base-url",
                                platform.base,
                                "--database-id",
                                Long.toString(databaseId),
                                "--cluster-id",
                                clusterId,
                                "--output",
                                evidenceDirectory.resolve("lineage.json").toString())
                        .redirectErrorStream(true)
                        .start();
        String output = new String(collect.getInputStream().readAllBytes());
        assertThat(collect.waitFor()).as(output).isZero();
        for (String mode : List.of("ha", "pitr", "blocked")) {
            var process =
                    new ProcessBuilder(
                                    "python3",
                                    "scripts/platform/run_acceptance.py",
                                    "verify",
                                    evidenceDirectory.resolve(mode + ".json").toString())
                            .redirectErrorStream(true)
                            .start();
            String result = new String(process.getInputStream().readAllBytes());
            assertThat(process.waitFor()).as(result).isEqualTo(mode.equals("blocked") ? 3 : 0);
            Files.writeString(evidenceDirectory.resolve(mode + "-result.json"), result);
        }
    }

    private void saveControlPlane(Path backup) throws Exception {
        var docker = DockerClientFactory.instance().client();
        docker.stopContainerCmd(platform.api.getContainerId()).withTimeout(30).exec();
        docker.stopContainerCmd(platform.agent.getContainerId()).withTimeout(30).exec();
        Path key = backup.resolve("credential-key");
        Files.writeString(key, platform.encryptionKey);
        Files.setPosixFilePermissions(
                key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        var dump =
                platform.metadata.execInContainer(
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysqldump -uroot"
                                + " --single-transaction --set-gtid-purged=OFF --databases test >"
                                + " /tmp/control.sql");
        assertThat(dump.getExitCode()).as(dump.getStderr()).isZero();
        platform.metadata.copyFileFromContainer(
                "/tmp/control.sql", backup.resolve("metadata.sql").toString());
        Path archive = backup.resolve("agent.tar");
        try (var stream =
                docker.copyArchiveFromContainerCmd(
                                platform.agent.getContainerId(), "/var/lib/db-fleet-agent")
                        .exec()) {
            Files.copy(stream, archive);
        }
    }

    private void restoreControlPlane(Path backup) throws Exception {
        platform.agent.close();
        platform.api.close();
        // 저장된 사본에서 실제로 복원되는지 확인하기 위해 테스트 Metadata만 비운다.
        assertThat(
                        platform.metadata
                                .execInContainer(
                                        "sh",
                                        "-c",
                                        "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot -e"
                                                + " 'DROP DATABASE test'")
                                .getExitCode())
                .isZero();
        platform.metadata.copyFileToContainer(
                MountableFile.forHostPath(backup.resolve("metadata.sql")), "/tmp/restore.sql");
        var restored =
                platform.metadata.execInContainer(
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot < /tmp/restore.sql");
        assertThat(restored.getExitCode()).as(restored.getStderr()).isZero();
        platform.encryptionKey = Files.readString(backup.resolve("credential-key"));
        platform.restoredAgentArchive = backup.resolve("agent.tar");
        platform.startApi();
        platform.startAgent();
    }

    private String databasePath() {
        return "/api/v1/database-instances/" + databaseId;
    }

    private String clusterPath() {
        return "/api/clusters/" + clusterId;
    }

    private String recoveryPath(long id) {
        return "/api/v1/database-instances/" + id + "/recoveries";
    }

    private JsonNode cluster() throws Exception {
        return platform.request("GET", clusterPath(), null, 200);
    }

    private JsonNode restore(long id, String endpoint) throws Exception {
        String path = recoveryPath(id);
        var input = new LinkedHashMap<String, Object>();
        input.put("purpose", "INSPECT");
        input.put("incidentAt", endpoint);
        input.put("requestId", "");
        input.put("excludedTransactions", List.of());
        var preparation = platform.request("POST", path + "/preview", input, 200);
        var ready =
                DataProtectionAcceptanceTest.awaitStatus(
                        platform,
                        path + "/preparations/" + preparation.path("preparationId").asLong(),
                        "SUCCEEDED");
        input.put("approvalToken", ready.path("result").path("approvalToken").asText());
        var run = platform.request("POST", path, input, 200);
        String runPath = path + "/" + run.path("id").asLong();
        var started = platform.request("POST", runPath + "/execute", null, 200);
        platform.resources.add(started.path("candidateId").asText());
        return DataProtectionAcceptanceTest.awaitStatus(platform, runPath, "PASSED");
    }

    private JsonNode recoveryRows(String candidate, String table, String columns) throws Exception {
        var result =
                platform.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-recovery-" + candidate,
                        "mysql",
                        "-uroot",
                        "--batch",
                        "--skip-column-names",
                        "-e",
                        "SELECT "
                                + columns
                                + " FROM "
                                + (table.equals("external_rows") ? "test" : "orders")
                                + "."
                                + table
                                + " ORDER BY 1");
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        var rows = new ArrayList<List<Integer>>();
        for (String row : result.getStdout().strip().split("\n")) {
            if (row.isBlank()) continue;
            var values = row.split("\t");
            rows.add(List.of(Integer.parseInt(values[0]), Integer.parseInt(values[1])));
        }
        return platform.json.valueToTree(rows);
    }

    private JsonNode awaitEligible(String id) throws Exception {
        var deadline = Instant.now().plus(OPERATION_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            for (var replica : platform.request("GET", clusterPath() + "/replicas", null, 200))
                if (id.equals(replica.path("instanceId").asText())
                        && replica.path("eligible").asBoolean()
                        && "APPLIED".equals(replica.path("routingState").asText())) return replica;
            Thread.sleep(500);
        }
        throw new AssertionError("새 Replica 준비 미완료");
    }

    private Set<String> ownedContainers() throws Exception {
        var result =
                platform.agent.execInContainer(
                        "docker", "ps", "-a", "--format", "{{.ID}} {{.Names}}");
        assertThat(result.getExitCode()).isZero();
        Set<String> owned = new TreeSet<>();
        for (String row : result.getStdout().split("\n"))
            if (platform.resources.stream().anyMatch(row::contains) || row.contains(clusterId))
                owned.add(row);
        return owned;
    }
}
