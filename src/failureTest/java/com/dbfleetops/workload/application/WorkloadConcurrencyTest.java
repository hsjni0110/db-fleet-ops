package com.dbfleetops.workload.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.topology.domain.*;
import com.dbfleetops.workload.domain.WorkloadRun;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** 격리된 메타데이터 MySQL에서 예약 경쟁과 명령·보고 잠금 순서를 검증합니다. */
@Tag("platform-acceptance")
@Testcontainers
@SpringBootTest(
        properties = {
            "db-fleetops.job-lease.reaper-enabled=false",
            "db-fleetops.task-lease.reaper-enabled=false"
        })
class WorkloadConcurrencyTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.0.39");
    private static final AtomicLong DATABASE_IDS = new AtomicLong(880000);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        properties.add(
                "spring.jpa.properties.hibernate.dialect",
                () -> "org.hibernate.dialect.MySQLDialect");
    }

    @Autowired EntityManager em;
    @Autowired ObjectMapper json;
    @Autowired CredentialCipher cipher;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired WorkloadAgentService agents;
    @MockitoSpyBean WorkloadService workloads;
    @MockitoBean com.dbfleetops.ha.adapter.HAObservationScheduler observations;

    record Fixture(
            Long agentId, String token, String hostId, String firstCluster, String secondCluster) {}

    @Test
    void concurrentStartsAdmitOnlyOneRunAfterWaitingForClusterLock() throws Exception {
        var fixture = fixture(4);
        var preview =
                workloads.prepare(
                        WorkloadRun.Kind.PREVIEW,
                        new WorkloadService.Request(
                                id(),
                                fixture.firstCluster(),
                                json.readTree(
                                        """
{"databaseName":"app","tableName":"orders","fingerprint":"v1","rules":[],
 "options":{"concurrency":4,"tps":100,"durationSeconds":30,"rowsPerTransaction":1,"seed":42}}
""")));
        agents.report(
                fixture.agentId(),
                preview.id(),
                new WorkloadAgentService.Report(
                        fixture.token(),
                        1,
                        "SUCCEEDED",
                        json.readTree(
                                """
                                {"blockedReasons":[],"schema":{"fingerprint":"v1"}}
                                """),
                        null,
                        true));
        var first = new WorkloadService.Start(id(), preview.id());
        var second = new WorkloadService.Start(id(), preview.id());
        assertAdmissionRace(
                DatabaseCluster.class,
                fixture.firstCluster(),
                "database_cluster",
                () -> workloads.start(first),
                () -> workloads.start(second));
        assertThat(active(fixture.firstCluster())).isEqualTo(1);
    }

    @Test
    void concurrentClustersCannotSpendTheSameRemainingHostBudget() throws Exception {
        var fixture = fixture(1);
        assertAdmissionRace(
                ManagedHost.class,
                fixture.hostId(),
                "managed_host",
                () ->
                        workloads.prepare(
                                WorkloadRun.Kind.INSPECT,
                                new WorkloadService.Request(
                                        id(), fixture.firstCluster(), json.createObjectNode())),
                () ->
                        workloads.prepare(
                                WorkloadRun.Kind.INSPECT,
                                new WorkloadService.Request(
                                        id(), fixture.secondCluster(), json.createObjectNode())));
        assertThat(active(fixture.firstCluster()) + active(fixture.secondCluster())).isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "select sum(cpu) from operation_reservation where host_id=?",
                                Double.class,
                                fixture.hostId()))
                .isEqualTo(0.5);
    }

    @Test
    void reportCanFinishBetweenCommandsForTwoClustersOnTheSameHost() throws Exception {
        var fixture = fixture(4);
        var first =
                workloads.prepare(
                        WorkloadRun.Kind.INSPECT,
                        new WorkloadService.Request(
                                id(), fixture.firstCluster(), json.createObjectNode()));
        var second =
                workloads.prepare(
                        WorkloadRun.Kind.INSPECT,
                        new WorkloadService.Request(
                                id(), fixture.secondCluster(), json.createObjectNode()));
        // 명령 정렬을 고정하고 두 번째 실행의 Job 잠금 직전에 최종 보고를 겹칩니다.
        jdbc.update(
                "update workload_run set updated_at=date_sub(now(6), interval 1 minute) where id=?",
                first.id());
        var beforeSecond = new CountDownLatch(1);
        var reportFinished = new CountDownLatch(1);
        doAnswer(
                        invocation -> {
                            if (Thread.currentThread().getName().equals("workload-command-poll")) {
                                beforeSecond.countDown();
                                assertThat(reportFinished.await(8, TimeUnit.SECONDS))
                                        .as(
                                                "the first command must release its host lock"
                                                    + " before the second command")
                                        .isTrue();
                            }
                            return invocation.callRealMethod();
                        })
                .when(workloads)
                .lockRun(eq(second.id()));
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> poll =
                    executor.submit(
                            () -> {
                                Thread.currentThread().setName("workload-command-poll");
                                return agents.commands(fixture.agentId(), fixture.token());
                            });
            assertThat(beforeSecond.await(8, TimeUnit.SECONDS)).isTrue();
            Future<?> report =
                    executor.submit(
                            () -> {
                                try {
                                    return agents.report(
                                            fixture.agentId(),
                                            second.id(),
                                            new WorkloadAgentService.Report(
                                                    fixture.token(),
                                                    1,
                                                    "SUCCEEDED",
                                                    json.createObjectNode(),
                                                    null,
                                                    true));
                                } finally {
                                    reportFinished.countDown();
                                }
                            });
            report.get(10, TimeUnit.SECONDS);
            poll.get(10, TimeUnit.SECONDS);
        }
        assertThat(workloads.get(second.id()).state()).isEqualTo("SUCCEEDED");
        assertThat(
                        jdbc.queryForObject(
                                "select count(*) from operation_reservation where command_id=?",
                                Long.class,
                                second.id()))
                .isZero();
    }

    private <T> void assertAdmissionRace(
            Class<T> entity,
            String key,
            String table,
            Callable<WorkloadService.View> first,
            Callable<WorkloadService.View> second)
            throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(3)) {
            var holder =
                    executor.submit(
                            () ->
                                    new TransactionTemplate(transactions)
                                            .executeWithoutResult(
                                                    status -> {
                                                        em.find(
                                                                entity,
                                                                key,
                                                                LockModeType.PESSIMISTIC_WRITE);
                                                        locked.countDown();
                                                        try {
                                                            if (!release.await(
                                                                    10, TimeUnit.SECONDS))
                                                                throw new AssertionError(
                                                                        "lock release timed out");
                                                        } catch (InterruptedException interrupted) {
                                                            Thread.currentThread().interrupt();
                                                            throw new AssertionError(interrupted);
                                                        }
                                                    }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var a = executor.submit(() -> admission(first));
            var b = executor.submit(() -> admission(second));
            try {
                // 둘 다 기존 잠금 앞에서 대기해야 REPEATABLE READ의 오래된 스냅샷을 재현합니다.
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                long waiting;
                do {
                    waiting =
                            jdbc.queryForObject(
                                    "select count(*) from information_schema.processlist where id"
                                        + " <> connection_id() and info like ? and info like '%for"
                                        + " update%'",
                                    Long.class, "%from " + table + "%");
                    if (waiting >= 2) break;
                    Thread.sleep(10);
                } while (System.nanoTime() < deadline);
                assertThat(waiting)
                        .as("both requests reached the locked admission row")
                        .isGreaterThanOrEqualTo(2);
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
            assertThat(a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    private int admission(Callable<WorkloadService.View> action) throws Exception {
        try {
            action.call();
            return 1;
        } catch (ResponseStatusException conflict) {
            assertThat(conflict.getStatusCode().value()).isEqualTo(409);
            return 0;
        }
    }

    private long active(String clusterId) {
        return jdbc.queryForObject(
                "select count(*) from workload_run where cluster_id=? and runtime_stopped=false",
                Long.class,
                clusterId);
    }

    private Fixture fixture(int runnerSlots) {
        return new TransactionTemplate(transactions)
                .execute(
                        status -> {
                            String token = id();
                            var agent =
                                    Agent.register(
                                            "workload-concurrency",
                                            "host",
                                            "127.0.0.1",
                                            "Linux",
                                            "test",
                                            token);
                            em.persist(agent);
                            em.flush();
                            var host = new ManagedHost(agent.getId(), id());
                            var resources = WorkloadService.RUNNER_RESOURCES;
                            host.setBudget(
                                    resources.cpu() * runnerSlots,
                                    resources.memoryBytes() * runnerSlots,
                                    resources.storageBytes() * runnerSlots);
                            em.persist(host);
                            var credential =
                                    new ProvisioningCredential(
                                            "test-service", cipher.encrypt("isolated-test-secret"));
                            em.persist(credential);
                            return new Fixture(
                                    agent.getId(),
                                    token,
                                    host.getId(),
                                    cluster(host, credential),
                                    cluster(host, credential));
                        });
    }

    private String cluster(ManagedHost host, ProvisioningCredential credential) {
        var primary =
                new InstanceDeployment(
                        id(),
                        host.getId(),
                        "profile",
                        credential.getId(),
                        DATABASE_IDS.incrementAndGet(),
                        1L);
        em.persist(primary);
        var cluster = new DatabaseCluster(id(), primary, "reader", 1, 3);
        cluster.routingReady("isolated-proxy", 3306, 3307);
        em.persist(cluster);
        return cluster.getId();
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
