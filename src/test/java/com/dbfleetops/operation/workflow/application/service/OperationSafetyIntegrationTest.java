package com.dbfleetops.operation.workflow.application.service;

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

@SpringBootTest
class OperationSafetyIntegrationTest {
    @Autowired
    com.dbfleetops.operation.workflow.adapter.integration.OperationSafetyController
            safetyController;

    @Autowired com.dbfleetops.operation.task.application.provided.TaskReports reports;

    @Test
    void cancellationStopsFollowingStepsAndTerminatesQueuedJob() {
        for (boolean running : java.util.List.of(false, true)) {
            var agent =
                    agents.register(
                            new RegisterAgentRequest(
                                    "cancel", "host", "ip", "linux", "arm64", "test"));
            Long jobId =
                    transaction.execute(
                            tx -> {
                                var job =
                                        com.dbfleetops.operation.job.domain.OperationJob.create(
                                                com.dbfleetops.operation.job.domain.JobType.BACKUP,
                                                1L,
                                                "test",
                                                null,
                                                java.time.LocalDateTime.now());
                                job.start(
                                        "test",
                                        java.time.LocalDateTime.now(),
                                        java.time.LocalDateTime.now().plusMinutes(2));
                                em.persist(job);
                                em.flush();
                                var task =
                                        OperationTask.createForJob(
                                                agent.agentId(),
                                                job.getId(),
                                                OperationTaskType.MYSQL_LOGICAL_BACKUP,
                                                "{}");
                                if (running)
                                    task.acquire(
                                            java.time.LocalDateTime.now(),
                                            java.time.LocalDateTime.now().plusMinutes(2));
                                em.persist(task);
                                return job.getId();
                            });
            safetyController.cancel(jobId);
            var task = tasks.findByOperationJobIdOrderByCreatedAtAsc(jobId).getFirst();
            if (running)
                reports.completeTask(
                        agent.agentId(),
                        task.getId(),
                        new com.dbfleetops.operation.task.dto.CompleteOperationTaskRequest(
                                agent.agentToken(),
                                1,
                                java.util.UUID.randomUUID().toString(),
                                "{}"));
            String status =
                    transaction.execute(
                            tx ->
                                    em.find(
                                                    com.dbfleetops.operation.job.domain.OperationJob
                                                            .class,
                                                    jobId)
                                            .getStatus()
                                            .name());
            assertThat(status).isEqualTo("CANCELLED");
            assertThat(tasks.findByOperationJobIdOrderByCreatedAtAsc(jobId)).hasSize(1);
        }
    }

    @Test
    void physicalInstanceConflictCrossesAgentBoundary() {
        String instanceId =
                transaction.execute(
                        tx -> {
                            var instance =
                                    com.dbfleetops.topology.domain.DatabaseInstance.external(
                                            java.util.UUID.randomUUID().toString());
                            em.persist(instance);
                            return instance.getId();
                        });
        for (int i = 0; i < 2; i++) {
            var agent =
                    agents.register(
                            new RegisterAgentRequest(
                                    "shared", "host", "ip", "linux", "arm64", "test"));
            var host =
                    hosts.save(
                            new com.dbfleetops.topology.domain.ManagedHost(
                                    agent.agentId(), "shared-" + java.util.UUID.randomUUID()));
            String decision =
                    transaction.execute(
                            tx -> {
                                var db =
                                        com.dbfleetops.database.domain.ManagedDatabase.register(
                                                new com.dbfleetops.database.domain
                                                        .DatabaseRegistration(
                                                        "shared",
                                                        "mysql",
                                                        3306,
                                                        "orders",
                                                        com.dbfleetops.database.domain
                                                                .DatabaseEngine.MYSQL,
                                                        "test",
                                                        null,
                                                        null,
                                                        null));
                                db.assignAgent(agent.agentId());
                                db.linkInstance(instanceId);
                                em.persist(db);
                                em.flush();
                                em.persist(
                                        new com.dbfleetops.topology.domain.InstanceObservation(
                                                db.getId(),
                                                instanceId,
                                                host.getId(),
                                                topology.targetVersion(db),
                                                "UP",
                                                java.time.Instant.now()));
                                var job =
                                        com.dbfleetops.operation.job.domain.OperationJob.create(
                                                com.dbfleetops.operation.job.domain.JobType
                                                        .CONFIGURATION_APPLY,
                                                db.getId(),
                                                "test",
                                                null,
                                                java.time.LocalDateTime.now());
                                job.captureTarget(topology.targetVersion(db), db.getInstanceId());
                                em.persist(job);
                                em.flush();
                                return safety.admitConfiguration(job);
                            });
            if (i == 0) assertThat(decision).isNull();
            else assertThat(decision).contains("충돌");
        }
    }

    @Test
    void malformedTaskDoesNotBlockFollowingQueue() {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "malformed", "host", "ip", "linux", "arm64", "test"));
        Long invalidId =
                transaction.execute(
                        tx -> {
                            var job =
                                    com.dbfleetops.operation.job.domain.OperationJob.create(
                                            com.dbfleetops.operation.job.domain.JobType.BACKUP,
                                            1L,
                                            "test",
                                            null,
                                            java.time.LocalDateTime.now());
                            job.start(
                                    "test",
                                    java.time.LocalDateTime.now(),
                                    java.time.LocalDateTime.now().plusMinutes(1));
                            em.persist(job);
                            em.flush();
                            var invalid =
                                    OperationTask.createForJob(
                                            agent.agentId(),
                                            job.getId(),
                                            OperationTaskType.MYSQL_LOGICAL_BACKUP,
                                            "null");
                            em.persist(invalid);
                            em.flush();
                            return invalid.getId();
                        });
        tasks.save(
                OperationTask.create(
                        agent.agentId(), OperationTaskType.COLLECT_LINUX_STATUS, "{}"));
        assertThat(acquisition.acquireNext(agent.agentId(), agent.agentToken()).hasTask())
                .isFalse();
        assertThat(acquisition.acquireNext(agent.agentId(), agent.agentToken()).hasTask()).isTrue();
        String status =
                transaction.execute(
                        tx -> tasks.findById(invalidId).orElseThrow().getStatus().name());
        assertThat(status).isEqualTo("BLOCKED");
    }

    @Autowired TaskAcquisition acquisition;
    @Autowired com.dbfleetops.operation.task.application.required.TaskStore commandStore;
    @Autowired com.dbfleetops.topology.adapter.ManagedHostRepository hosts;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired jakarta.persistence.EntityManager em;
    @Autowired OperationSafety safety;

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
        }
    }

    @Test
    void offlineSourceDoesNotPreventIsolatedRestore() {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "offline", "host", "ip", "linux", "arm64", "test"));
        var host =
                new com.dbfleetops.topology.domain.ManagedHost(
                        agent.agentId(), "offline-" + java.util.UUID.randomUUID());
        host.setBudget(1, 1073741824L, 10737418240L);
        hosts.save(host);
        assertThat(reserveFixture(host, "offline")).isNull();
    }

    @Test
    void changedPhysicalTargetRejectsQueuedCommand() {
        var agent =
                agents.register(
                        new RegisterAgentRequest(
                                "replaced", "host", "ip", "linux", "arm64", "test"));
        var host =
                new com.dbfleetops.topology.domain.ManagedHost(
                        agent.agentId(), "replaced-" + java.util.UUID.randomUUID());
        host.setBudget(1, 1073741824L, 10737418240L);
        hosts.save(host);
        assertThat(reserveFixture(host, "replaced")).contains("물리 인스턴스");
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
                                    suffix.equals("offline") ? "DOWN" : "UP",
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
                    if (suffix.equals("replaced")) db.linkInstance("replacement");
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
