package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.*;

import java.util.Map;
import java.util.UUID;

@Tag("platform-acceptance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TransitionAcceptanceTest {
    private static final java.time.Duration READ_ROUTE_TIMEOUT = java.time.Duration.ofSeconds(30);
    private static final long READ_ROUTE_POLL_MILLIS = 250;
    final ProvisioningAcceptanceTest platform = new ProvisioningAcceptanceTest();
    String clusterId;
    private String primary;
    long databaseId;
    private com.fasterxml.jackson.databind.JsonNode originalArtifact;
    private String repairedReplica;

    final String evidenceRunId = UUID.randomUUID().toString();
    final java.nio.file.Path evidenceDirectory =
            java.nio.file.Path.of("build/reports/platform/step08", evidenceRunId);

    @BeforeAll
    void start() throws Exception {
        platform.platformProfile = "api";
        platform.startPlatform();
        // 여러 번 전환한 원본 볼륨을 보존하는 시나리오의 디스크 예약 예산이다.
        platform.request(
                "PUT",
                "/api/v1/hosts/" + platform.host + "/budget",
                Map.of("cpu", 4, "memoryBytes", 4294967296L, "storageBytes", 85899345920L),
                200);
        primary = UUID.randomUUID().toString();
        platform.resources.add(primary);
        platform.request("POST", "/api/instances", platform.input(primary), 202);
        databaseId = platform.await(primary, "AVAILABLE").path("databaseId").asLong();
        var schema =
                platform.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + primary,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'CREATE TABLE"
                                + " orders.ha_commits(request_id INT PRIMARY KEY, amount INT NOT"
                                + " NULL)'");
        assertThat(schema.getExitCode()).isZero();
        awaitPrimaryObservation(primary);
        platform.request(
                "PUT",
                "/api/databases/" + databaseId + "/protection/policy",
                Map.of("enabled", true, "intervalSeconds", 3600, "retentionDays", 7),
                200);
        originalArtifact = awaitArtifact(primary);
        String reader =
                platform.request(
                                "POST",
                                "/api/instance-credentials",
                                Map.of(
                                        "username",
                                        "ha_reader",
                                        "password",
                                        "ha-read-test-password"),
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
                        primary,
                        "readCredentialRef",
                        reader,
                        "minimumReplicas",
                        1,
                        "maximumReplicas",
                        4),
                201);
    }

    @Test
    @Order(1)
    void policyCanBeConfiguredWithoutStartingTransition() throws Exception {
        var policy =
                platform.request(
                        "PUT",
                        "/api/clusters/" + clusterId + "/ha-policy",
                        Map.of("enabled", false),
                        200);
        assertThat(policy.path("enabled").asBoolean()).isFalse();
        assertThat(policy.path("version").asLong()).isPositive();
        var state = platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
        assertThat(state.path("incidents")).isEmpty();
    }

    @Test
    @Order(2)
    void disabledPolicyNeverStartsAutomaticTransition() throws Exception {
        String replica = UUID.randomUUID().toString();
        platform.resources.add(replica);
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
        java.time.Instant readyDeadline = java.time.Instant.now().plusSeconds(90);
        boolean ready = false;
        while (java.time.Instant.now().isBefore(readyDeadline)) {
            var replicas =
                    platform.request("GET", "/api/clusters/" + clusterId + "/replicas", null, 200);
            if (replicas.size() == 1 && replicas.get(0).path("eligible").asBoolean()) {
                ready = true;
                break;
            }
            Thread.sleep(500);
        }
        assertThat(ready)
                .withFailMessage(
                        "Replica 실제 복제·읽기 경로 준비 실패: %s",
                        platform.request(
                                "GET", "/api/clusters/" + clusterId + "/replicas", null, 200))
                .isTrue();
        awaitAssessment("HEALTHY");
        var cut =
                platform.agent.execInContainer(
                        "docker",
                        "network",
                        "disconnect",
                        platform.network.getId(),
                        "fleetops-db-" + primary);
        assertThat(cut.getExitCode()).isZero();
        try {
            var failed = awaitAssessment("CONFIRMED");
            assertThat(failed.path("incidents").size()).isEqualTo(1);
            assertThat(failed.path("incidents").get(0).path("jobId").isNull()).isTrue();
        } finally {
            platform.agent.execInContainer(
                    "docker",
                    "network",
                    "connect",
                    "--alias",
                    "fleetops-db-" + primary,
                    platform.network.getId(),
                    "fleetops-db-" + primary);
        }
        awaitAssessment("HEALTHY");
    }

    @Test
    @Order(3)
    void proxyFailureDoesNotPromoteDatabase() throws Exception {
        platform.request(
                "PUT", "/api/clusters/" + clusterId + "/ha-policy", Map.of("enabled", true), 200);
        awaitAssessment("HEALTHY");
        String proxy = "fleetops-proxy-" + clusterId;
        assertThat(platform.agent.execInContainer("docker", "stop", proxy).getExitCode()).isZero();
        try {
            var routingFailure = awaitAssessment("ROUTING_FAILURE");
            for (var incident : routingFailure.path("incidents"))
                assertThat(incident.path("jobId").isNull()).isTrue();
            assertThat(
                            platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                                    .path("primaryInstanceId")
                                    .asText())
                    .isEqualTo(primary);
        } finally {
            platform.agent.execInContainer("docker", "start", proxy);
        }
        awaitAssessment("HEALTHY");
    }

    @Test
    @Order(4)
    void unreachablePrimaryCannotAuthorizePromotion() throws Exception {
        awaitAssessment("HEALTHY");
        assertThat(
                        platform.agent
                                .execInContainer("docker", "kill", "fleetops-db-" + primary)
                                .getExitCode())
                .isZero();
        try {
            java.time.Instant deadline = java.time.Instant.now().plusSeconds(35);
            com.fasterxml.jackson.databind.JsonNode blocked = null;
            while (java.time.Instant.now().isBefore(deadline)) {
                var status =
                        platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
                for (var run : status.path("transitions")) {
                    if (run.path("state").asText().equals("BLOCKED")) blocked = run;
                }
                if (blocked != null) break;
                Thread.sleep(500);
            }
            assertThat(blocked).as("최종 GTID 미확인 전환은 BLOCKED로 표시").isNotNull();
            assertThat(blocked.path("serviceRestored").asBoolean()).isFalse();
            assertThat(blocked.path("serviceRestoredAt").isNull()).isTrue();
            saveEvidence(
                    "blocked",
                    Map.of(
                            "mode",
                            "BLOCKED",
                            "transition",
                            blocked,
                            "beforePrimary",
                            primary,
                            "afterPrimary",
                            platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                                    .path("primaryInstanceId")
                                    .asText()));
            assertThat(
                            platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                                    .path("primaryInstanceId")
                                    .asText())
                    .isEqualTo(primary);
        } finally {
            platform.agent.execInContainer("docker", "start", "fleetops-db-" + primary);
        }
        awaitAssessment("HEALTHY");
    }

    @Test
    @Order(5)
    void activeWriteTransactionTimeoutAbortsTransition() throws Exception {
        awaitAssessment("HEALTHY");
        var write =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return sourceSql(
                                        "START TRANSACTION; INSERT INTO orders.ha_commits"
                                                + " VALUES(30,300); SELECT SLEEP(60); COMMIT;");
                            } catch (Exception error) {
                                throw new java.util.concurrent.CompletionException(error);
                            }
                        });
        java.time.Instant pendingDeadline = java.time.Instant.now().plusSeconds(5);
        boolean pending = false;
        while (java.time.Instant.now().isBefore(pendingDeadline)) {
            var active =
                    sourceSql(
                            "SELECT COUNT(*) FROM information_schema.innodb_trx WHERE"
                                    + " trx_is_read_only=0;");
            if (active.getStdout().trim().equals("1")) {
                pending = true;
                break;
            }
            Thread.sleep(100);
        }
        assertThat(pending).as("기존 쓰기 트랜잭션 실행 확인").isTrue();
        assertThat(
                        platform.agent
                                .execInContainer(
                                        "docker",
                                        "network",
                                        "disconnect",
                                        platform.network.getId(),
                                        "fleetops-db-" + primary)
                                .getExitCode())
                .isZero();
        try {
            java.time.Instant deadline = java.time.Instant.now().plusSeconds(50);
            com.fasterxml.jackson.databind.JsonNode aborted = null;
            while (java.time.Instant.now().isBefore(deadline)) {
                var state =
                        platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
                for (var run : state.path("transitions")) {
                    if (run.path("reason").asText().contains("기존 쓰기 트랜잭션 대기 시간 초과")) aborted = run;
                }
                if (aborted != null) break;
                Thread.sleep(500);
            }
            assertThat(aborted).as("장기 트랜잭션 때문에 전환 중단").isNotNull();
            assertThat(aborted.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(aborted.path("mutationStarted").asBoolean()).isFalse();
            assertThat(aborted.path("serviceRestored").asBoolean()).isFalse();
            var evidence =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(aborted.path("evidenceJson").asText());
            var stages = evidence.path("stages");
            assertThat(stages.has("WRITE_DRAIN_ABORTED")).as("30초 중단 시각 증거").isTrue();
            var elapsed =
                    java.time.Duration.between(
                            java.time.Instant.parse(stages.path("WRITE_DRAIN_STARTED").asText()),
                            java.time.Instant.parse(stages.path("WRITE_DRAIN_ABORTED").asText()));
            assertThat(elapsed.toMillis()).isBetween(29_000L, 32_000L);
            assertThat(sourceSql("SELECT @@global.super_read_only;").getStdout().trim())
                    .isEqualTo("0");
            assertThat(
                            platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                                    .path("primaryInstanceId")
                                    .asText())
                    .isEqualTo(primary);
        } finally {
            platform.agent.execInContainer(
                    "docker",
                    "network",
                    "connect",
                    "--alias",
                    "fleetops-db-" + primary,
                    platform.network.getId(),
                    "fleetops-db-" + primary);
            assertThat(write.get(70, java.util.concurrent.TimeUnit.SECONDS).getExitCode())
                    .as("기존 연결의 트랜잭션은 강제 롤백 없이 커밋")
                    .isZero();
        }
        assertThat(
                        sourceSql(
                                        "SELECT COUNT(*) FROM orders.ha_commits WHERE request_id=30"
                                                + " AND amount=300;")
                                .getStdout()
                                .trim())
                .isEqualTo("1");
        awaitAssessment("HEALTHY");
    }

    private org.testcontainers.containers.Container.ExecResult sourceSql(String sql)
            throws Exception {
        return platform.agent.execInContainer(
                "docker",
                "exec",
                "fleetops-db-" + primary,
                "sh",
                "-c",
                "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot --batch --skip-column-names"
                        + " -e \"$1\"",
                "sh",
                sql);
    }

    @Test
    @Order(6)
    void observedFailureAutomaticallyRestoresService() throws Exception {
        awaitAssessment("HEALTHY");
        var before = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        int writePort = before.path("writePort").asInt();
        try (var connection = connect(writePort);
                var sql = connection.createStatement()) {
            sql.execute("INSERT INTO orders.ha_commits VALUES(1,700)");
        }
        var haBefore = snapshot(writePort);
        var haProof = new java.util.LinkedHashMap<String, Object>();
        haProof.put("mode", "HA");
        haProof.put("cutoff", java.time.Instant.now().toString());
        haProof.put("before", haBefore.get("rows"));
        haProof.put("sourceUuid", haBefore.get("uuid"));
        haProof.put(
                "acknowledged",
                java.util.List.of(java.util.List.of(1, 700), java.util.List.of(30, 300)));
        // 성공 응답 원장을 장애 주입 전에 DB 밖에 남긴다.
        saveEvidence("ha", haProof);
        platform.request(
                "PUT", "/api/clusters/" + clusterId + "/ha-policy", Map.of("enabled", true), 200);
        awaitAssessment("HEALTHY");
        assertThat(
                        platform.agent
                                .execInContainer(
                                        "docker",
                                        "network",
                                        "disconnect",
                                        platform.network.getId(),
                                        "fleetops-db-" + primary)
                                .getExitCode())
                .isZero();
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(90);
        String promoted = primary;
        while (java.time.Instant.now().isBefore(deadline)) {
            promoted =
                    platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                            .path("primaryInstanceId")
                            .asText();
            if (!primary.equals(promoted)) break;
            Thread.sleep(500);
        }
        assertThat(promoted).as("수동 전환 호출 없이 새 Primary 반영").isNotEqualTo(primary);
        try (var connection = connect(writePort);
                var sql = connection.createStatement()) {
            var acknowledged =
                    sql.executeQuery(
                            "SELECT COUNT(*) FROM orders.ha_commits WHERE request_id=1 AND"
                                    + " amount=700");
            assertThat(acknowledged.next()).isTrue();
            assertThat(acknowledged.getInt(1)).isEqualTo(1);
            sql.execute("INSERT INTO orders.ha_commits VALUES(2,900)");
        }
        var old =
                platform.agent.execInContainer(
                        "docker",
                        "inspect",
                        "--format",
                        "{{.State.Running}} {{.HostConfig.RestartPolicy.Name}}",
                        "fleetops-db-" + primary);
        assertThat(old.getStdout().trim()).isEqualTo("false no");
        long completedAutomaticJobs = 0;
        for (var transition :
                platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200)
                        .path("transitions")) {
            if ("HA_FAILOVER".equals(transition.path("intent").asText())
                    && promoted.equals(transition.path("targetInstanceId").asText())
                    && transition.path("serviceRestored").asBoolean()) {
                completedAutomaticJobs++;
                assertRecordedTransitionTimeline(transition.path("id").asText());
            }
        }
        assertThat(completedAutomaticJobs).as("실제 관측에 의한 성공 전환 Job은 한 개").isEqualTo(1);
        var haAfter = snapshot(writePort);
        haProof.put("after", haAfter.get("rows"));
        haProof.put("targetUuid", haAfter.get("uuid"));
        haProof.put("quiesced", true);
        saveEvidence("ha", haProof);
    }

    private void assertRecordedTransitionTimeline(String transitionId) throws Exception {
        var timeline =
                platform.request(
                        "GET",
                        "/api/clusters/" + clusterId + "/transitions/" + transitionId + "/timeline",
                        null,
                        200);
        assertThat(timeline.path("coverage").asText()).isEqualTo("RECORDED");
        var phases = new java.util.HashSet<String>();
        for (var event : timeline.path("events")) {
            phases.add(event.path("phase").asText());
            assertThat(event.path("occurredAt").asText()).isNotBlank();
        }
        assertThat(phases)
                .as("실제 전환의 제어 이력과 Agent 차단 근거")
                .contains("REQUESTED", "SERVICE_RESTORED", "SOURCE_FENCED", "TARGET_PROMOTED");
        saveEvidence("ha-timeline", Map.of("timeline", timeline));
    }

    @Test
    @Order(7)
    void nextBackupUsesNewPrimaryAndRepairRestoresDesiredReplicaCount() throws Exception {
        String promoted =
                platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                        .path("primaryInstanceId")
                        .asText();
        var artifact = awaitArtifact(promoted);
        assertThat(artifact.path("sourceInstanceId").asText()).isEqualTo(promoted);
        assertThat(artifact.path("sourceUuid")).isNotEqualTo(originalArtifact.path("sourceUuid"));
        var artifacts =
                platform.request(
                        "GET", "/api/databases/" + databaseId + "/protection/artifacts", null, 200);
        boolean oldLineagePreserved = false;
        for (var old : artifacts) {
            if (old.path("id").asLong() == originalArtifact.path("id").asLong()) {
                assertThat(old.path("sourceInstanceId"))
                        .isEqualTo(originalArtifact.path("sourceInstanceId"));
                assertThat(old.path("sourceUuid")).isEqualTo(originalArtifact.path("sourceUuid"));
                oldLineagePreserved = true;
            }
        }
        assertThat(oldLineagePreserved).isTrue();
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(90);
        boolean protectedState = false;
        while (java.time.Instant.now().isBefore(deadline)) {
            var status = platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
            for (var run : status.path("transitions")) {
                if (promoted.equals(run.path("targetInstanceId").asText())
                        && "PROTECTED".equals(run.path("protectionState").asText()))
                    protectedState = true;
            }
            if (protectedState) break;
            Thread.sleep(500);
        }
        var protectionStatus =
                platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
        var replicaStatus =
                platform.request("GET", "/api/clusters/" + clusterId + "/replicas", null, 200);
        assertThat(protectedState)
                .withFailMessage("실제 보호 복원 미완료: %s, 사본: %s", protectionStatus, replicaStatus)
                .isTrue();
        int ready = 0;
        for (var replica :
                platform.request("GET", "/api/clusters/" + clusterId + "/replicas", null, 200)) {
            if (replica.path("eligible").asBoolean()) {
                repairedReplica = replica.path("instanceId").asText();
                platform.resources.add(repairedReplica);
                ready++;
            }
        }
        assertThat(ready).isEqualTo(1);
        assertThat(
                        platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                                .path("targetReplicas")
                                .asInt())
                .isEqualTo(1);
    }

    @Test
    @Order(8)
    void plannedSwitchoverUsesTheSameVerifiedTransition() throws Exception {
        var current = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        String sourceId = current.path("primaryInstanceId").asText();
        awaitPrimaryObservation(sourceId);
        String candidateId = repairedReplica;
        assertThat(candidateId).as("후속 보호에서 자동 보충한 적격 사본").isNotNull();
        current = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        var request =
                Map.of(
                        "requestId",
                        UUID.randomUUID().toString(),
                        "targetInstanceId",
                        candidateId,
                        "topologyVersion",
                        current.path("topologyVersion").asLong());
        var first =
                platform.request(
                        "POST", "/api/clusters/" + clusterId + "/switchover", request, 202);
        var repeated =
                platform.request(
                        "POST", "/api/clusters/" + clusterId + "/switchover", request, 202);
        assertThat(first.path("jobId").asLong()).isEqualTo(repeated.path("jobId").asLong());
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(60);
        boolean switched = false;
        while (java.time.Instant.now().isBefore(deadline)) {
            var cluster = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
            if (candidateId.equals(cluster.path("primaryInstanceId").asText())) {
                switched = true;
                break;
            }
            Thread.sleep(500);
        }
        assertThat(switched).as("계획 전환도 실제 서비스 검증 후 Primary 변경").isTrue();
        try (var connection = connect(current.path("writePort").asInt());
                var sql = connection.createStatement()) {
            var rows =
                    sql.executeQuery(
                            "SELECT COUNT(*) FROM orders.ha_commits WHERE request_id IN(1,2)");
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(2);
            sql.execute("INSERT INTO orders.ha_commits VALUES(3,500)");
        }
    }

    @Test
    @Order(9)
    void pitrCutoverPreservesApprovedHistoryWithoutReplayingRejectedDelete() throws Exception {
        var cluster = platform.request("GET", "/api/clusters/" + clusterId, null, 200);
        String sourceId = cluster.path("primaryInstanceId").asText();
        java.time.Instant protectedDeadline = java.time.Instant.now().plusSeconds(120);
        boolean protectedState = sourceId.equals(primary);
        while (!protectedState && java.time.Instant.now().isBefore(protectedDeadline)) {
            for (var transition :
                    platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200)
                            .path("transitions")) {
                if (sourceId.equals(transition.path("targetInstanceId").asText())
                        && "PROTECTED".equals(transition.path("protectionState").asText()))
                    protectedState = true;
            }
            if (protectedState) break;
            Thread.sleep(500);
        }
        assertThat(protectedState).as("PITR 전 현재 보호 작업 완료").isTrue();
        platform.request(
                "PUT", "/api/clusters/" + clusterId + "/ha-policy", Map.of("enabled", false), 200);
        platform.request(
                "PUT",
                "/api/v1/database-instances/" + databaseId + "/recovery-rules",
                java.util.List.of(
                        Map.of(
                                "name",
                                "음수 결제 금지",
                                "query",
                                "SELECT COUNT(*) FROM ha_commits WHERE amount < 0")),
                200);
        var artifact = awaitArtifact(sourceId);
        int inserted;
        try (var connection = connect(cluster.path("writePort").asInt());
                var sql = connection.createStatement()) {
            inserted = sql.executeUpdate("INSERT IGNORE INTO orders.ha_commits VALUES(1,700)");
        }
        if (inserted > 0) artifact = awaitLogAdvance(sourceId, artifact);
        // 승인 대상 행과 확정 끝점이 동일한 쓰기 경계에 있도록 표식 거래를 수집한다.
        try (var connection = connect(cluster.path("writePort").asInt());
                var sql = connection.createStatement()) {
            sql.executeUpdate("INSERT INTO orders.ha_commits VALUES(90,0)");
        }
        artifact = awaitLogAdvance(sourceId, artifact);
        String targetTime = artifact.path("confirmedAt").asText();
        var approvedSnapshot = snapshot(cluster.path("writePort").asInt());
        var pitrProof = new java.util.LinkedHashMap<String, Object>();
        pitrProof.put("mode", "PITR");
        pitrProof.put("cutoff", targetTime);
        pitrProof.put("before", approvedSnapshot.get("rows"));
        pitrProof.put("sourceUuid", approvedSnapshot.get("uuid"));
        saveEvidence("pitr", pitrProof);
        Thread.sleep(1100);
        try (var connection = connect(cluster.path("writePort").asInt());
                var sql = connection.createStatement()) {
            assertThat(sql.executeUpdate("DELETE FROM orders.ha_commits WHERE request_id=1"))
                    .isEqualTo(1);
        }
        awaitLogAdvance(sourceId, artifact);
        String recovery = "/api/v1/database-instances/" + databaseId + "/recoveries";
        var input = new java.util.LinkedHashMap<String, Object>();
        input.put("purpose", "RESUME_SERVICE");
        input.put("incidentAt", targetTime);
        input.put("requestId", "");
        input.put("excludedTransactions", java.util.List.of());
        var preparation = platform.request("POST", recovery + "/preview", input, 200);
        var prepared =
                DataProtectionAcceptanceTest.awaitStatus(
                        platform,
                        recovery + "/preparations/" + preparation.path("preparationId").asLong(),
                        "SUCCEEDED");
        input.put("approvalToken", prepared.path("result").path("approvalToken").asText());
        var run = platform.request("POST", recovery, input, 200);
        String runPath = recovery + "/" + run.path("id").asLong();
        var started = platform.request("POST", runPath + "/execute", null, 200);
        String candidate = started.path("candidateId").asText();
        platform.resources.add(candidate);
        DataProtectionAcceptanceTest.awaitStatus(platform, runPath, "PASSED");
        platform.request("POST", runPath + "/approve", null, 200);
        var approved = DataProtectionAcceptanceTest.awaitStatus(platform, runPath, "APPROVED");
        assertThat(approved.path("approvalExpiresAt").asText()).isNotBlank();
        platform.request(
                "POST",
                runPath + "/switch",
                Map.of("excludedData", false, "reprocessing", true),
                409);
        String cutoverRequestId = UUID.randomUUID().toString();
        var accepted =
                platform.request(
                        "POST",
                        runPath + "/switch",
                        Map.of(
                                "requestId",
                                cutoverRequestId,
                                "excludedData",
                                true,
                                "reprocessing",
                                true),
                        202);
        assertThat(accepted.path("intent").asText()).isEqualTo("PITR_CUTOVER");
        var repeated =
                platform.request(
                        "POST",
                        runPath + "/switch",
                        Map.of(
                                "requestId",
                                cutoverRequestId,
                                "excludedData",
                                true,
                                "reprocessing",
                                true),
                        202);
        assertThat(repeated.path("jobId")).isEqualTo(accepted.path("jobId"));
        java.time.Instant cutoverDeadline = java.time.Instant.now().plusSeconds(90);
        boolean switched = false;
        while (java.time.Instant.now().isBefore(cutoverDeadline)) {
            if (candidate.equals(
                    platform.request("GET", "/api/clusters/" + clusterId, null, 200)
                            .path("primaryInstanceId")
                            .asText())) {
                switched = true;
                break;
            }
            Thread.sleep(500);
        }
        assertThat(switched)
                .withFailMessage(
                        "PITR 전환 실패: %s",
                        platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200))
                .isTrue();
        var restoredSnapshot = snapshot(cluster.path("writePort").asInt());
        pitrProof.put("after", restoredSnapshot.get("rows"));
        pitrProof.put("targetUuid", restoredSnapshot.get("uuid"));
        pitrProof.put("quiesced", true);
        saveEvidence("pitr", pitrProof);
        try (var connection = connect(cluster.path("writePort").asInt());
                var sql = connection.createStatement()) {
            var preserved =
                    sql.executeQuery("SELECT COUNT(*) FROM orders.ha_commits WHERE request_id=1");
            assertThat(preserved.next()).isTrue();
            assertThat(preserved.getInt(1)).as("승인에서 제외한 DELETE를 다시 적용하지 않음").isEqualTo(1);
            sql.executeUpdate("INSERT INTO orders.ha_commits VALUES(4,400)");
        }
        var old =
                platform.agent.execInContainer(
                        "docker",
                        "inspect",
                        "--format",
                        "{{.State.Running}} {{.HostConfig.RestartPolicy.Name}}",
                        "fleetops-db-" + sourceId);
        assertThat(old.getStdout().trim()).isEqualTo("false no");
        var afterCompletion =
                platform.request(
                        "POST",
                        runPath + "/switch",
                        Map.of(
                                "requestId",
                                cutoverRequestId,
                                "excludedData",
                                true,
                                "reprocessing",
                                true),
                        202);
        assertThat(afterCompletion.path("jobId")).isEqualTo(accepted.path("jobId"));
        var baseline = awaitArtifact(candidate);
        assertThat(baseline.path("sourceUuid")).isEqualTo(accepted.path("targetUuid"));
        java.time.Instant repairDeadline = java.time.Instant.now().plusSeconds(120);
        boolean protectedAfterPitr = false;
        while (java.time.Instant.now().isBefore(repairDeadline)) {
            for (var transition :
                    platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200)
                            .path("transitions")) {
                if (candidate.equals(transition.path("targetInstanceId").asText())
                        && "PROTECTED".equals(transition.path("protectionState").asText()))
                    protectedAfterPitr = true;
            }
            if (protectedAfterPitr) break;
            Thread.sleep(500);
        }
        assertThat(protectedAfterPitr)
                .withFailMessage(
                        "PITR 후 보호 재연결 미완료: %s",
                        platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200))
                .isTrue();
        awaitPitrReplicaRead(cluster.path("readPort").asInt());
    }

    private void awaitPitrReplicaRead(int readPort) throws Exception {
        var deadline = java.time.Instant.now().plus(READ_ROUTE_TIMEOUT);
        java.sql.SQLException lastConnectionFailure = null;
        // 라우팅 명령 접수와 HAProxy의 다음 상태 확인은 별개이므로 실제 읽기로 준비를 확인한다.
        while (java.time.Instant.now().isBefore(deadline)) {
            try (var connection = connect(readPort, "ha_reader", "ha-read-test-password");
                    var sql = connection.createStatement();
                    var rows =
                            sql.executeQuery(
                                    "SELECT COUNT(*) FROM orders.ha_commits WHERE request_id IN"
                                        + " (1,4)")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).as("복구본에서 새로 만든 사본의 실제 읽기").isEqualTo(2);
                return;
            } catch (java.sql.SQLException failure) {
                // 연결 실패만 제한적으로 재시도한다. 인증·SQL 오류와 데이터 불일치는 즉시 실패한다.
                if (failure.getSQLState() == null || !failure.getSQLState().startsWith("08")) {
                    throw failure;
                }
                lastConnectionFailure = failure;
            }
            Thread.sleep(READ_ROUTE_POLL_MILLIS);
        }
        throw new AssertionError("PITR 후 읽기 경로가 30초 안에 준비되지 않았습니다.", lastConnectionFailure);
    }

    com.fasterxml.jackson.databind.JsonNode awaitLogAdvance(
            String sourceId, com.fasterxml.jackson.databind.JsonNode previous) throws Exception {
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(30);
        while (java.time.Instant.now().isBefore(deadline)) {
            var current = awaitArtifact(sourceId);
            if (current.path("confirmedPosition").asLong()
                            > previous.path("confirmedPosition").asLong()
                    || !current.path("confirmedFile")
                            .asText()
                            .equals(previous.path("confirmedFile").asText())) return current;
            Thread.sleep(500);
        }
        throw new AssertionError("실제 쓰기 이후 Binlog 수집 미확인");
    }

    com.fasterxml.jackson.databind.JsonNode awaitArtifact(String sourceInstanceId)
            throws Exception {
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(100);
        while (java.time.Instant.now().isBefore(deadline)) {
            var artifacts =
                    platform.request(
                            "GET",
                            "/api/databases/" + databaseId + "/protection/artifacts",
                            null,
                            200);
            for (var artifact : artifacts) {
                if (sourceInstanceId.equals(artifact.path("sourceInstanceId").asText())
                        && "AVAILABLE".equals(artifact.path("state").asText())) return artifact;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("새 물리 출처의 백업·격리 복원·로그 수집 근거 미도달");
    }

    void awaitPrimaryObservation(String instanceId) throws Exception {
        long databaseId =
                platform.request("GET", "/api/instances/" + instanceId, null, 200)
                        .path("databaseId")
                        .asLong();
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(20);
        while (java.time.Instant.now().isBefore(deadline)) {
            var observation =
                    platform.request(
                            "GET",
                            "/api/v1/database-instances/" + databaseId + "/topology",
                            null,
                            200);
            if (instanceId.equals(observation.path("instanceId").asText())
                    && "UP".equals(observation.path("status").asText())) return;
            Thread.sleep(500);
        }
        throw new AssertionError("새 Primary의 실제 인스턴스 관측 미도달");
    }

    java.sql.Connection connect(int port) throws Exception {
        return connect(port, "orders_app", "service-test-password");
    }

    java.sql.Connection connect(int port, String username, String password) throws Exception {
        return java.sql.DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:"
                        + port
                        + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=1000&socketTimeout=3000",
                username,
                password);
    }

    com.fasterxml.jackson.databind.JsonNode awaitAssessment(String expected) throws Exception {
        java.time.Instant deadline = java.time.Instant.now().plusSeconds(25);
        com.fasterxml.jackson.databind.JsonNode latest = null;
        while (java.time.Instant.now().isBefore(deadline)) {
            latest = platform.request("GET", "/api/clusters/" + clusterId + "/ha", null, 200);
            if (expected.equals(latest.path("assessment").path("state").asText())
                    && (!expected.equals("CONFIRMED") || latest.path("incidents").size() > 0))
                return latest;
            Thread.sleep(500);
        }
        throw new AssertionError("HA 관측 상태 " + expected + " 미도달: " + latest);
    }

    Map<String, Object> snapshot(int port) throws Exception {
        try (var connection = connect(port);
                var sql = connection.createStatement()) {
            var rows = new java.util.ArrayList<java.util.List<Integer>>();
            var result =
                    sql.executeQuery(
                            "SELECT request_id, amount FROM orders.ha_commits ORDER BY request_id");
            while (result.next()) rows.add(java.util.List.of(result.getInt(1), result.getInt(2)));
            var uuid = sql.executeQuery("SELECT @@server_uuid");
            assertThat(uuid.next()).isTrue();
            return Map.of("rows", rows, "uuid", uuid.getString(1));
        }
    }

    void saveEvidence(String name, Map<String, Object> values) throws Exception {
        var proof = new java.util.LinkedHashMap<String, Object>(values);
        proof.put("runId", evidenceRunId);
        proof.put("databaseId", databaseId);
        proof.put("clusterId", clusterId);
        java.nio.file.Files.createDirectories(evidenceDirectory);
        java.nio.file.Files.writeString(
                evidenceDirectory.resolve(name + ".json"),
                platform.json.writerWithDefaultPrettyPrinter().writeValueAsString(proof));
    }

    @AfterAll
    void stop() throws Exception {
        if (platform.agent != null && platform.agent.isRunning() && clusterId != null) {
            if (platform.api != null && platform.api.isRunning()) {
                for (var replica :
                        platform.request(
                                "GET", "/api/clusters/" + clusterId + "/replicas", null, 200)) {
                    String id = replica.path("instanceId").asText();
                    if (!platform.resources.contains(id)) platform.resources.add(id);
                }
            }
            platform.agent.execInContainer("docker", "rm", "-f", "fleetops-proxy-" + clusterId);
        }
        platform.stopPlatform();
    }
}
