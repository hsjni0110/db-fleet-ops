package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;

import java.net.http.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Tag("platform-acceptance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReadScalingAcceptanceTest {
    private final ProvisioningAcceptanceTest platform = new ProvisioningAcceptanceTest();
    private String clusterId;
    private int readPort;
    private final List<Object> evidence = new ArrayList<>();
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private Instant previousEnd;
    private double offeredRate;

    @BeforeAll
    void start() throws Exception {
        platform.platformProfile = "api";
        platform.separateWorker = true;
        platform.startPlatform();
        String primary = UUID.randomUUID().toString();
        platform.resources.add(primary);
        platform.request("POST", "/api/instances", platform.input(primary), 202);
        var source = platform.await(primary, "AVAILABLE");
        var ddl =
                platform.agent.execInContainer(
                        "docker",
                        "exec",
                        "fleetops-db-" + primary,
                        "sh",
                        "-c",
                        "MYSQL_PWD=\"$(cat /run/fleetops-root)\" mysql -uroot -e 'CREATE TABLE"
                                + " orders.read_items(id INT PRIMARY KEY, quantity INT NOT NULL)'");
        assertThat(ddl.getExitCode()).isZero();
        try (var connection =
                        connection(
                                source.path("publishedPort").asInt(),
                                "orders_app",
                                "service-test-password");
                var statement = connection.createStatement()) {
            try (var insert = connection.prepareStatement("INSERT INTO read_items VALUES (?,?)")) {
                for (int i = 1; i <= 10000; i++) {
                    insert.setInt(1, i);
                    insert.setInt(2, i % 10);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
        var credential =
                platform.request(
                        "POST",
                        "/api/instance-credentials",
                        Map.of("username", "orders_reader", "password", "scale-read-test-password"),
                        200);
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
                        credential.path("credentialRef").asText(),
                        "minimumReplicas",
                        1,
                        "maximumReplicas",
                        4),
                201);
        String replica = UUID.randomUUID().toString();
        platform.resources.add(replica);
        platform.request(
                "POST",
                path("/replicas"),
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
        for (int i = 0; i < 120 && ready() < 1; i++) Thread.sleep(1000);
        assertThat(ready()).isEqualTo(1);
        readPort = cluster().path("readPort").asInt();
        platform.request("PUT", path("/ha-policy"), Map.of("enabled", false), 200);
        for (int i = 0; i < 30; i++) {
            if (platform.request("GET", path("/ha"), null, 200)
                    .path("assessment")
                    .path("state")
                    .asText()
                    .equals("HEALTHY")) break;
            Thread.sleep(1000);
        }
    }

    private Connection connection(int port, String user, String password) throws Exception {
        return DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:"
                        + port
                        + "/orders?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=3000&socketTimeout=5000&rewriteBatchedStatements=true",
                user,
                password);
    }

    private String path(String suffix) {
        return "/api/clusters/" + clusterId + suffix;
    }

    private JsonNode cluster() throws Exception {
        return platform.request("GET", path(""), null, 200);
    }

    private JsonNode replicas() throws Exception {
        return platform.request("GET", path("/replicas"), null, 200);
    }

    private long ready() throws Exception {
        long count = 0;
        for (var replica : replicas()) if (replica.path("eligible").asBoolean()) count++;
        return count;
    }

    /** 연결 수명을 한 계측 구간으로 제한해 새 사본에도 읽기가 도달하게 한다. */
    private Map<String, Object> measure(int seconds) throws Exception {
        var start = previousEnd == null ? Instant.now() : previousEnd;
        long beginning = System.nanoTime();
        long deadline = beginning + TimeUnit.SECONDS.toNanos(seconds);
        var latencies = Collections.synchronizedList(new ArrayList<Double>());
        var errors = new java.util.concurrent.atomic.AtomicLong();
        var firstError = new java.util.concurrent.atomic.AtomicReference<String>();
        var connections = Collections.synchronizedList(new ArrayList<Connection>());
        var local = new ThreadLocal<Connection>();
        java.util.function.LongConsumer read =
                scheduled -> {
                    try {
                        var connection = local.get();
                        if (connection == null) {
                            connection =
                                    connection(
                                            readPort, "orders_reader", "scale-read-test-password");
                            connections.add(connection);
                            local.set(connection);
                        }
                        try (var query = connection.createStatement();
                                var result =
                                        query.executeQuery(
                                                "SELECT @@server_uuid, SUM(quantity) FROM"
                                                        + " read_items")) {
                            result.next();
                            assertThat(result.getLong(2)).isEqualTo(45000);
                            seen.add(result.getString(1));
                            latencies.add((System.nanoTime() - scheduled) / 1_000_000.0);
                        }
                    } catch (Exception failure) {
                        errors.incrementAndGet();
                        firstError.compareAndSet(null, failure.getMessage());
                        // 끊어진 연결을 재사용하는 무한 실패 루프로 호스트 부하를 왜곡하지 않는다.
                        var broken = local.get();
                        local.remove();
                        try {
                            if (broken != null) broken.close();
                            Thread.sleep(100);
                        } catch (Exception cleanup) {
                            if (cleanup instanceof InterruptedException)
                                Thread.currentThread().interrupt();
                        }
                    }
                };
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<?>>();
            if (offeredRate == 0) {
                for (int worker = 0; worker < 4; worker++)
                    tasks.add(
                            pool.submit(
                                    () -> {
                                        while (System.nanoTime() < deadline)
                                            read.accept(System.nanoTime());
                                    }));
            } else {
                var slots = new Semaphore(256);
                for (int request = 0; request < Math.round(offeredRate * seconds); request++) {
                    long scheduled = beginning + (long) (request * 1_000_000_000.0 / offeredRate);
                    long wait = scheduled - System.nanoTime();
                    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                    if (!slots.tryAcquire()) {
                        errors.incrementAndGet();
                        firstError.compareAndSet(null, "부하 생성기 대기열 포화");
                        continue;
                    }
                    tasks.add(
                            pool.submit(
                                    () -> {
                                        try {
                                            read.accept(scheduled);
                                        } finally {
                                            slots.release();
                                        }
                                    }));
                }
            }
            for (var task : tasks) task.get();
        } finally {
            for (var connection : connections) connection.close();
        }
        previousEnd = Instant.now();
        Collections.sort(latencies);
        double elapsed = Duration.between(start, previousEnd).toMillis() / 1000.0;
        var value = new LinkedHashMap<String, Object>();
        value.put("start", start.toString());
        value.put("end", previousEnd.toString());
        value.put("inFlight", 0);
        value.put("offered", latencies.size() + errors.get());
        value.put("completed", latencies.size() + errors.get());
        value.put("errors", errors.get());
        value.put(
                "p95Millis",
                latencies.isEmpty()
                        ? null
                        : latencies.get((int) Math.ceil(latencies.size() * .95) - 1));
        evidence.add(
                Map.of(
                        "sample",
                        value,
                        "ready",
                        ready(),
                        "completedRps",
                        latencies.size() / elapsed,
                        "configuredArrivalRate",
                        offeredRate));
        if (errors.get() > 0) {
            evidence.add(
                    Map.of(
                            "replicasAtFailure",
                            replicas(),
                            "haAtFailure",
                            platform.request("GET", path("/ha"), null, 200)));
            var proxyLog =
                    platform.agent.execInContainer("docker", "logs", "fleetops-proxy-" + clusterId);
            evidence.add(Map.of("proxyLogAtFailure", proxyLog.getStdout() + proxyLog.getStderr()));
        }
        assertThat(errors.get()).as("실제 읽기 오류: %s", firstError.get()).isZero();
        return value;
    }

    @Test
    void agentObservedLoadCreatesReplicaWithoutApplicationMetrics() throws Exception {
        offeredRate = 0;
        platform.request(
                "PUT",
                path("/read-scaling"),
                Map.of(
                        "enabled",
                        true,
                        "scaleOutCpuPercent",
                        70,
                        "scaleInCpuPercent",
                        25,
                        "scaleOutDiskReadMiB",
                        0),
                200);
        Set<String> original = new HashSet<>();
        for (var row : replicas()) original.add(row.path("instanceId").asText());
        previousEnd = null;
        String createdId = null;
        for (int window = 0; window < 18; window++) {
            measure(10);
            evidence.add(platform.request("GET", path("/read-scaling"), null, 200));
            for (var row : replicas()) {
                String id = row.path("instanceId").asText();
                if (!original.contains(id)) {
                    createdId = id;
                    if (!platform.resources.contains(id)) platform.resources.add(id);
                    if (!row.path("eligible").asBoolean()) {
                        platform.request(
                                "GET", "/api/clusters/replicas/" + id + "/readiness", null, 503);
                        assertThat(seen).doesNotContain(row.path("serverUuid").asText());
                    }
                }
            }
            if (createdId != null && ready() == 2) break;
        }
        assertThat(createdId).as("실제 읽기 계측으로 생성된 사본").isNotNull();
        assertThat(ready()).isEqualTo(2);
        String newUuid = null;
        for (var row : replicas())
            if (row.path("instanceId").asText().equals(createdId))
                newUuid = row.path("serverUuid").asText();
        seen.clear();
        for (int repeat = 0; repeat < 3; repeat++) measure(10);
        assertThat(seen).contains(newUuid);
        assertThat(replicas()).hasSize(2);
        evidence.add(
                Map.of(
                        "scaleOutCpuPercent",
                        70,
                        "scaleInCpuPercent",
                        25,
                        "newReplicaServedReads",
                        true,
                        "limitation",
                        "동일 Docker 호스트·4개 연결·10초 연결 수명·폐쇄형 읽기 부하"));
    }

    @AfterAll
    void stop() throws Exception {
        Path output = Path.of("build/reports/platform/step07-read-scaling.json");
        Files.createDirectories(output.getParent());
        Files.writeString(
                output,
                platform.json.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        try {
            if (clusterId != null)
                for (var row : replicas()) {
                    String id = row.path("instanceId").asText();
                    if (!platform.resources.contains(id)) platform.resources.add(id);
                }
        } finally {
            if (clusterId != null && platform.agent != null && platform.agent.isRunning()) {
                platform.agent.execInContainer("docker", "rm", "-f", "fleetops-proxy-" + clusterId);
            }
            platform.stopPlatform();
        }
    }
}
