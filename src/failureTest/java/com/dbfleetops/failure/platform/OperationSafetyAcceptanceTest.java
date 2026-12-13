package com.dbfleetops.failure.platform;

import com.dbfleetops.operation.shared.application.required.OperationSafety;
import com.dbfleetops.operation.task.application.provided.TaskAcquisition;
import com.dbfleetops.operation.task.adapter.persistence.JpaOperationTaskRepository;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.assertj.core.api.Assertions.*;

@org.junit.jupiter.api.Tag("platform-acceptance")
@SpringBootTest
class OperationSafetyAcceptanceTest {
    @Autowired com.dbfleetops.operation.job.application.provided.JobOperations jobs;
    @Autowired com.dbfleetops.database.infra.ManagedDatabaseRepository databases;
    @Test void sameRequestReturnsSameJob() {
        var db=databases.save(com.dbfleetops.database.domain.ManagedDatabase.register(new com.dbfleetops.database.dto.RegisterManagedDatabaseRequest(
                "idempotency","mysql",3306,"orders",com.dbfleetops.database.domain.DatabaseEngine.MYSQL,"test",null,null,null)));
        var input=new com.dbfleetops.operation.job.dto.CreateBackupJobRequest("operator","backup");
        var first=jobs.createBackupJob(db.getId(),"request-1",input);
        assertThat(jobs.createBackupJob(db.getId(),"request-1",input).jobId()).isEqualTo(first.jobId());
        assertThatThrownBy(()->jobs.createBackupJob(db.getId(),"request-1",new com.dbfleetops.operation.job.dto.CreateBackupJobRequest("operator","changed")))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void foreignHostAndExternalDeleteAreDenied() {
        var guard=new com.dbfleetops.operation.workflow.application.service.OperationGuard();
        var request=new com.dbfleetops.operation.workflow.application.service.OperationGuard.OperationIntent(
            com.dbfleetops.operation.workflow.application.service.OperationGuard.Kind.RETIRE,"host","target","v1","request",
            com.dbfleetops.operation.workflow.application.service.OperationGuard.Resources.NONE);
        for(var host:java.util.List.of("host","other")) {
            var snapshot=new com.dbfleetops.operation.workflow.application.service.OperationGuard.ResourceSnapshot(false,host,"v1",true,java.util.List.of(),
                com.dbfleetops.operation.workflow.application.service.OperationGuard.Resources.NONE,com.dbfleetops.operation.workflow.application.service.OperationGuard.Resources.NONE);
            assertThat(guard.evaluate(request,snapshot).allowed()).isFalse();
        }
    }
    @Test void lostReplyDoesNotRepeatSideEffect() throws Exception {
        assertThat(org.testcontainers.DockerClientFactory.instance().isDockerAvailable()).isTrue();
        try(var agent=new org.testcontainers.containers.GenericContainer<>("fleetops-foundation-agent:step01")) {
            agent.withCreateContainerCmdModifier(cmd->cmd.withEntrypoint("sleep")).withCommand("infinity")
                .withFileSystemBind("/var/run/docker.sock","/var/run/docker.sock")
                .withEnv("FOUNDATION_DOCKER","true")
                .withCopyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath("build/foundation-monitor.test",0755),"/tmp/safety.test");
            agent.start();
            var result=agent.execInContainer("/tmp/safety.test","-test.v","-test.run","^TestSafety(LostReplyDockerAndSQL|CancellationDoesNotBlockMonitoring)$","-test.timeout","3m");
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("build/reports/platform"));
            java.nio.file.Files.writeString(java.nio.file.Path.of("build/reports/platform/safety.txt"),result.getStdout()+result.getStderr());
            assertThat(result.getExitCode()).withFailMessage(result.getStdout()+result.getStderr()).isZero();
            assertThat(result.getStdout()).contains("create=1 replayRows=1 delete=1").doesNotContain("SKIP");
        }
    }
    @Autowired TaskAcquisition acquisition;
    @Autowired com.dbfleetops.topology.adapter.ManagedHostRepository hosts;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired jakarta.persistence.EntityManager em;
    @Autowired OperationSafety safety;
    @Test void budgetCannotBeDoubleReserved() throws Exception {
        var agent=agents.register(new RegisterAgentRequest("budget","host","ip","linux","arm64","test"));
        var host=new com.dbfleetops.topology.domain.ManagedHost(agent.agentId(),"budget-"+java.util.UUID.randomUUID());
        host.setBudget(1,1073741824L,10737418240L);
        hosts.save(host);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var futures=pool.invokeAll(java.util.List.<java.util.concurrent.Callable<String>>of(
                () -> reserveFixture(host,"a"), () -> reserveFixture(host,"b")));
            assertThat(futures.stream().filter(f->{try{return f.get()==null;}catch(Exception e){throw new RuntimeException(e);}}).toList()).hasSize(1);
        } finally { pool.shutdownNow(); }
    }
    private String reserveFixture(com.dbfleetops.topology.domain.ManagedHost host,String suffix) {
        return transaction.execute(status -> {
            var db=com.dbfleetops.database.domain.ManagedDatabase.register(new com.dbfleetops.database.dto.RegisterManagedDatabaseRequest(
                "budget-"+suffix,"mysql",3306,"orders",com.dbfleetops.database.domain.DatabaseEngine.MYSQL,"test",null,null,null));
            db.assignAgent(host.getAgentId());em.persist(db);em.flush();
            String version=topology.targetVersion(db);
            em.persist(new com.dbfleetops.topology.domain.InstanceObservation(db.getId(),null,host.getId(),version,"UP",java.time.Instant.now()));
            var job=com.dbfleetops.operation.job.domain.OperationJob.create(com.dbfleetops.operation.job.domain.JobType.RECOVERY,
                db.getId(),"test",suffix,java.time.LocalDateTime.now());em.persist(job);em.flush();
            var task=OperationTask.createForJob(host.getAgentId(),job.getId(),OperationTaskType.MYSQL_RECOVERY_RESTORE,"{}");em.persist(task);em.flush();
            return safety.admit(task);
        });
    }
    @Autowired com.dbfleetops.topology.application.TopologyService topology;
    @Autowired AgentService agents;
    @Autowired JpaOperationTaskRepository tasks;
    @Test void unscopedMutationCannotBeAcquired() {
        var agent = agents.register(new RegisterAgentRequest("safety","host","ip","linux","arm64","test"));
        var task = tasks.save(OperationTask.create(agent.agentId(),OperationTaskType.MYSQL_RECOVERY_RESTORE,"{}"));
        assertThat(acquisition.acquireNext(agent.agentId(),agent.agentToken()).hasTask()).isFalse();
        assertThat(tasks.findById(task.getId()).orElseThrow().getErrorCode()).isEqualTo("OPERATION_BLOCKED");
    }
}
