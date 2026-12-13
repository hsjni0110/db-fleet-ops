package com.dbfleetops.operation.workflow.application.service;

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

@SpringBootTest
class OperationSafetyIntegrationTest {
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
