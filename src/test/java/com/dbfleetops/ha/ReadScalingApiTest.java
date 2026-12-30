package com.dbfleetops.ha;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import com.dbfleetops.replication.application.ClusterService;
import com.dbfleetops.topology.adapter.ManagedHostRepository;
import com.dbfleetops.topology.application.InstanceProvisioningService;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@SpringBootTest(
        properties = "spring.datasource.url=jdbc:h2:mem:readscaling;MODE=MySQL;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class ReadScalingApiTest {
    @Autowired MockMvc api;
    @Autowired AgentService agents;
    @Autowired ManagedHostRepository hosts;
    @Autowired InstanceProvisioningService provisioning;
    @Autowired ClusterService clusters;
    @Autowired TransactionTemplate transaction;
    @Autowired EntityManager em;
    @Autowired ObjectMapper json;
    @Autowired com.dbfleetops.replication.application.ReplicaService replicas;
    @Autowired com.dbfleetops.replication.application.ReplicaAdmissionService admission;

    private ClusterService.View cluster() {
        var agent =
                agents.register(
                        new RegisterAgentRequest("scale", "host", "ip", "linux", "arm64", "test"));
        var host = hosts.save(new ManagedHost(agent.agentId(), "daemon-" + UUID.randomUUID()));
        var instance =
                provisioning.create(
                        new InstanceProvisioningService.Create(
                                UUID.randomUUID().toString(),
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("writer", "test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    var uuid = UUID.randomUUID().toString();
                    em.find(InstanceDeployment.class, instance.instanceId())
                            .available("runtime", uuid, 33060);
                    em.persist(
                            DatabaseInstance.managed(
                                    instance.instanceId(), host.getId(), "runtime", uuid));
                });
        return clusters.create(
                new ClusterService.Create(
                        UUID.randomUUID().toString(),
                        instance.instanceId(),
                        provisioning.credential("reader", "test-password"),
                        2,
                        4));
    }

    @Test
    void automaticJobExplainsItsOrigin() {
        var cluster = cluster();
        var replica =
                replicas.createForReadScaling(
                        cluster.clusterId(),
                        new com.dbfleetops.replication.application.ReplicaService.Create(
                                UUID.randomUUID().toString(),
                                cluster.hostId(),
                                cluster.primaryInstanceId(),
                                "INSTANCE_USER_DATA"));
        var requestedBy =
                transaction.execute(
                        tx ->
                                em.find(
                                                com.dbfleetops.operation.job.domain.OperationJob
                                                        .class,
                                                replica.jobId())
                                        .getRequestedBy());
        org.assertj.core.api.Assertions.assertThat(requestedBy).isEqualTo("read-autoscaling");
    }

    @Autowired com.dbfleetops.ha.application.ReadScalingService scaling;

    @Test
    void resourcePolicyNeedsNoReporterAndRemovedReportApiIsUnavailable() throws Exception {
        var cluster = cluster();
        api.perform(
                        put("/api/clusters/" + cluster.clusterId() + "/read-scaling")
                                .contentType("application/json")
                                .content(
                                        "{\"enabled\":true,\"scaleOutCpuPercent\":70,\"scaleInCpuPercent\":25,\"scaleOutDiskReadMiB\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("enabled").value(true))
                .andExpect(jsonPath("reporterId").doesNotExist());
        scaling.tick(cluster.clusterId());
        api.perform(get("/api/clusters/" + cluster.clusterId() + "/read-scaling"))
                .andExpect(jsonPath("pendingJobId").isEmpty());
        api.perform(
                        post("/api/clusters/" + cluster.clusterId() + "/read-metrics")
                                .contentType("application/json")
                                .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void sharedBudgetBlocksScaleOut() {
        var cluster = cluster();
        org.assertj.core.api.Assertions.assertThat(
                        admission.scaleOutBlockReason(cluster.clusterId()))
                .contains("예산");
        transaction.executeWithoutResult(
                tx -> {
                    var host = em.find(ManagedHost.class, cluster.hostId());
                    host.setBudget(4, 4L * 1024 * 1024 * 1024, 40L * 1024 * 1024 * 1024);
                    em.persist(
                            new com.dbfleetops.operation.workflow.domain.OperationReservation(
                                    "pitr-" + UUID.randomUUID(),
                                    host.getId(),
                                    "recovery-copy",
                                    com.dbfleetops.operation.workflow.domain.OperationKind.RESTORE,
                                    new com.dbfleetops.operation.workflow.domain
                                            .ResourceRequirements(
                                            4, 4L * 1024 * 1024 * 1024, 40L * 1024 * 1024 * 1024)));
                });
        org.assertj.core.api.Assertions.assertThat(
                        admission.scaleOutBlockReason(cluster.clusterId()))
                .contains("예산");
    }

    @Test
    void invalidCpuThresholdIsRejected() throws Exception {
        var cluster = cluster();
        api.perform(
                        put("/api/clusters/" + cluster.clusterId() + "/read-scaling")
                                .contentType("application/json")
                                .content(
                                        "{\"enabled\":true,\"scaleOutCpuPercent\":20,\"scaleInCpuPercent\":25,\"scaleOutDiskReadMiB\":0}"))
                .andExpect(status().isBadRequest());
    }
}
