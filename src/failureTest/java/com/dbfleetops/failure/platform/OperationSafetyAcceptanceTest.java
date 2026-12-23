package com.dbfleetops.failure.platform;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import com.dbfleetops.operation.shared.application.required.OperationSafety;
import com.dbfleetops.operation.task.adapter.persistence.JpaOperationTaskRepository;
import com.dbfleetops.operation.task.application.provided.TaskAcquisition;
import com.dbfleetops.operation.task.domain.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@org.junit.jupiter.api.Tag("platform-acceptance")
@SpringBootTest
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
class OperationSafetyAcceptanceTest {
    @Autowired org.springframework.test.web.servlet.MockMvc api;

    @Test
    void budgetApiShowsExplicitConfigurationAndReservations() throws Exception {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "api-budget", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "api-" + java.util.UUID.randomUUID()));
        String url = "/api/v1/hosts/" + host.getId() + "/budget";
        api.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                                .isOk())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.budget.cpu")
                                .value(0.0));
        var result =
                api.perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .put(url)
                                        .contentType(
                                                org.springframework.http.MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"cpu\":1,\"memoryBytes\":1073741824,\"storageBytes\":10737418240}"))
                        .andExpect(
                                org.springframework.test.web.servlet.result.MockMvcResultMatchers
                                        .status()
                                        .isOk())
                        .andExpect(
                                org.springframework.test.web.servlet.result.MockMvcResultMatchers
                                        .jsonPath("$.budget.cpu")
                                        .value(1.0))
                        .andReturn();
        java.nio.file.Files.createDirectories(java.nio.file.Path.of("build/reports/platform"));
        java.nio.file.Files.writeString(
                java.nio.file.Path.of("build/reports/platform/budget-api.json"),
                result.getResponse().getContentAsString());
    }

    @Autowired com.dbfleetops.operation.task.application.provided.ExpiredTasks expired;

    @Test
    void lateResultAfterLeaseExpiryCompletesSameJobThroughApi() throws Exception {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "late-result", "host", "ip", "linux", "arm64", "test"));
        Long[] ids =
                transaction.execute(
                        tx -> {
                            var now = java.time.LocalDateTime.now();
                            var job =
                                    com.dbfleetops.operation.job.domain.OperationJob.create(
                                            com.dbfleetops.operation.job.domain.JobType.BACKUP,
                                            1L,
                                            "test",
                                            null,
                                            now);
                            job.start("test", now, now.plusMinutes(2));
                            em.persist(job);
                            em.flush();
                            var task =
                                    OperationTask.createForJob(
                                            agent.agentId(),
                                            job.getId(),
                                            OperationTaskType.MYSQL_LOGICAL_BACKUP,
                                            "{\"verifyAfterBackup\":false}");
                            task.acquire(now.minusMinutes(2), now.minusMinutes(1));
                            em.persist(task);
                            em.flush();
                            return new Long[] {job.getId(), task.getId()};
                        });
        expired.recoverExpiredTasks();
        String body =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(
                                java.util.Map.of(
                                        "agentToken",
                                        agent.agentToken(),
                                        "executionAttempt",
                                        1,
                                        "resultReportId",
                                        java.util.UUID.randomUUID().toString(),
                                        "resultPayloadJson",
                                        "{}"));
        String url = "/internal/v1/agents/" + agent.agentId() + "/tasks/" + ids[1] + "/complete";
        for (int attempt = 0; attempt < 2; attempt++) {
            var result =
                    api.perform(
                                    org.springframework.test.web.servlet.request
                                            .MockMvcRequestBuilders.post(url)
                                            .contentType(
                                                    org.springframework.http.MediaType
                                                            .APPLICATION_JSON)
                                            .content(body))
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.status()
                                            .isOk())
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.jsonPath("$.status")
                                            .value("SUCCEEDED"))
                            .andReturn();
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("build/reports/platform"));
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of("build/reports/platform/late-result-api.json"),
                    result.getResponse().getContentAsString());
        }
        assertThat(jobs.getJob(ids[0]).status().name()).isEqualTo("SUCCEEDED");
        assertThat(tasks.findByOperationJobIdOrderByCreatedAtAsc(ids[0])).hasSize(1);
    }

    static final org.testcontainers.mysql.MySQLContainer metadata =
            new org.testcontainers.mysql.MySQLContainer("mysql:8.0.39");

    @org.springframework.test.context.DynamicPropertySource
    static void metadataProperties(
            org.springframework.test.context.DynamicPropertyRegistry properties) {
        metadata.start();
        properties.add("spring.datasource.url", metadata::getJdbcUrl);
        properties.add("spring.datasource.username", metadata::getUsername);
        properties.add("spring.datasource.password", metadata::getPassword);
        properties.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        properties.add(
                "spring.jpa.properties.hibernate.dialect",
                () -> "org.hibernate.dialect.MySQLDialect");
    }

    @Autowired com.dbfleetops.operation.job.application.provided.JobOperations jobs;
    @Autowired com.dbfleetops.database.infra.ManagedDatabaseRepository databases;

    @Test
    void sameRequestReturnsSameJob() {
        var db =
                databases.save(
                        com.dbfleetops.database.domain.ManagedDatabase.register(
                                new com.dbfleetops.database.domain.DatabaseRegistration(
                                        "idempotency",
                                        "mysql",
                                        3306,
                                        "orders",
                                        com.dbfleetops.database.domain.DatabaseEngine.MYSQL,
                                        "test",
                                        null,
                                        null,
                                        null)));
        var input =
                new com.dbfleetops.operation.job.dto.CreateBackupJobRequest("operator", "backup");
        var first = jobs.createBackupJob(db.getId(), "request-1", input);
        assertThat(jobs.createBackupJob(db.getId(), "request-1", input).jobId())
                .isEqualTo(first.jobId());
        assertThatThrownBy(
                        () ->
                                jobs.createBackupJob(
                                        db.getId(),
                                        "request-1",
                                        new com.dbfleetops.operation.job.dto.CreateBackupJobRequest(
                                                "operator", "changed")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void foreignHostAndExternalDeleteAreDenied() {
        var guard = new com.dbfleetops.operation.workflow.application.service.OperationGuard();
        var request =
                new com.dbfleetops.operation.workflow.application.service.OperationGuard
                        .OperationIntent(
                        com.dbfleetops.operation.workflow.domain.OperationKind.RETIRE,
                        "host",
                        "target",
                        "v1",
                        "request",
                        com.dbfleetops.operation.workflow.domain.ResourceRequirements.NONE);
        for (var host : java.util.List.of("host", "other")) {
            var snapshot =
                    new com.dbfleetops.operation.workflow.application.service.OperationGuard
                            .ResourceSnapshot(
                            false,
                            host,
                            "v1",
                            true,
                            java.util.List.of(),
                            com.dbfleetops.operation.workflow.domain.ResourceRequirements.NONE,
                            com.dbfleetops.operation.workflow.domain.ResourceRequirements.NONE);
            assertThat(guard.evaluate(request, snapshot).allowed()).isFalse();
        }
    }

    @Test
    void lostReplyDoesNotRepeatSideEffect() throws Exception {
        assertThat(org.testcontainers.DockerClientFactory.instance().isDockerAvailable()).isTrue();
        try (var agent =
                new org.testcontainers.containers.GenericContainer<>(
                        "fleetops-foundation-agent:step01")) {
            agent.withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
                    .withCommand("infinity")
                    .withFileSystemBind("/var/run/docker.sock", "/var/run/docker.sock")
                    .withEnv("FOUNDATION_DOCKER", "true")
                    .withCopyFileToContainer(
                            org.testcontainers.utility.MountableFile.forHostPath(
                                    "build/foundation-monitor.test", 0755),
                            "/tmp/safety.test");
            agent.start();
            var result =
                    agent.execInContainer(
                            "/tmp/safety.test",
                            "-test.v",
                            "-test.run",
                            "^TestSafety(LostReplyDockerAndSQL|CancellationDoesNotBlockMonitoring)$",
                            "-test.timeout",
                            "3m");
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("build/reports/platform"));
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of("build/reports/platform/safety.txt"),
                    result.getStdout() + result.getStderr());
            assertThat(result.getExitCode())
                    .withFailMessage(result.getStdout() + result.getStderr())
                    .isZero();
            assertThat(result.getStdout())
                    .contains("create=1 replayRows=1 delete=1")
                    .doesNotContain("SKIP");
        }
    }

    @Autowired TaskAcquisition acquisition;
    @Autowired com.dbfleetops.operation.task.application.required.TaskStore commandStore;
    @Autowired com.dbfleetops.topology.adapter.ManagedHostRepository hosts;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired jakarta.persistence.EntityManager em;
    @Autowired OperationSafety safety;
    volatile java.util.concurrent.CyclicBarrier reservationBarrier;

    @Test
    void budgetCannotBeDoubleReserved() throws Exception {
        var agent =
                agents.register(
                        new RegisterAgentRequest("budget", "host", "ip", "linux", "arm64", "test"));
        var host =
                new com.dbfleetops.topology.domain.ManagedHost(
                        agent.agentId(), "budget-" + java.util.UUID.randomUUID());
        host.setBudget(1, 1073741824L, 10737418240L);
        hosts.save(host);
        reservationBarrier = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var futures =
                    pool.invokeAll(
                            java.util.List.<java.util.concurrent.Callable<String>>of(
                                    () -> reserveFixture(host, "a"),
                                    () -> reserveFixture(host, "b")));
            assertThat(
                            futures.stream()
                                    .filter(
                                            f -> {
                                                try {
                                                    return f.get() == null;
                                                } catch (Exception e) {
                                                    throw new RuntimeException(e);
                                                }
                                            })
                                    .toList())
                    .hasSize(1);
        } finally {
            pool.shutdownNow();
            reservationBarrier = null;
        }
    }

    private String reserveFixture(com.dbfleetops.topology.domain.ManagedHost host, String suffix) {
        return transaction.execute(
                status -> {
                    var db =
                            com.dbfleetops.database.domain.ManagedDatabase.register(
                                    new com.dbfleetops.database.domain.DatabaseRegistration(
                                            "budget-" + suffix,
                                            "mysql",
                                            3306,
                                            "orders",
                                            com.dbfleetops.database.domain.DatabaseEngine.MYSQL,
                                            "test",
                                            null,
                                            null,
                                            null));
                    db.assignAgent(host.getAgentId());
                    em.persist(db);
                    em.flush();
                    String version = topology.targetVersion(db);
                    em.persist(
                            new com.dbfleetops.topology.domain.InstanceObservation(
                                    db.getId(),
                                    null,
                                    host.getId(),
                                    version,
                                    "UP",
                                    java.time.Instant.now()));
                    var job =
                            com.dbfleetops.operation.job.domain.OperationJob.create(
                                    com.dbfleetops.operation.job.domain.JobType.RECOVERY,
                                    db.getId(),
                                    "test",
                                    suffix,
                                    java.time.LocalDateTime.now());
                    job.start(
                            "test",
                            java.time.LocalDateTime.now(),
                            java.time.LocalDateTime.now().plusMinutes(1));
                    em.persist(job);
                    em.flush();
                    var task =
                            OperationTask.createForJob(
                                    host.getAgentId(),
                                    job.getId(),
                                    OperationTaskType.MYSQL_RECOVERY_RESTORE,
                                    "{\"candidateId\":\"" + java.util.UUID.randomUUID() + "\"}");
                    commandStore.save(task);
                    em.flush();
                    // 두 요청 모두 이전 스냅샷을 만든 뒤 호스트 잠금을 경쟁한다.
                    em.createQuery("select count(r) from OperationReservation r").getSingleResult();
                    if (reservationBarrier != null)
                        try {
                            reservationBarrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    return safety.admit(task);
                });
    }

    @Autowired com.dbfleetops.topology.application.TopologyService topology;
    @Autowired AgentService agents;
    @Autowired JpaOperationTaskRepository tasks;

    @Test
    void unscopedMutationCannotBeAcquired() {
        var agent =
                agents.register(
                        new RegisterAgentRequest("safety", "host", "ip", "linux", "arm64", "test"));
        var task =
                tasks.save(
                        OperationTask.create(
                                agent.agentId(),
                                OperationTaskType.MYSQL_RECOVERY_RESTORE,
                                "{\"candidateId\":\"" + java.util.UUID.randomUUID() + "\"}"));
        assertThat(acquisition.acquireNext(agent.agentId(), agent.agentToken()).hasTask())
                .isFalse();
        String errorCode =
                transaction.execute(
                        tx -> tasks.findById(task.getId()).orElseThrow().getErrorCode());
        assertThat(errorCode).isEqualTo("OPERATION_BLOCKED");
    }
}
