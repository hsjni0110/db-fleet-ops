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

import java.time.Instant;
import java.util.Map;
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
    private static final String TOKEN = "read-metrics-test-token-32-characters";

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

    private void configure(String id) throws Exception {
        api.perform(
                        put("/api/clusters/" + id + "/read-scaling")
                                .contentType("application/json")
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "enabled",
                                                        true,
                                                        "reporterId",
                                                        "orders",
                                                        "reporterToken",
                                                        TOKEN,
                                                        "capacityPerReplica",
                                                        100,
                                                        "targetP95Millis",
                                                        50))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("enabled").value(true))
                .andExpect(
                        content()
                                .string(
                                        org.hamcrest.Matchers.not(
                                                org.hamcrest.Matchers.containsString(TOKEN))));
    }

    @Test
    void authenticatedReadMetricsAreBoundToTopologyAndCannotReplay() throws Exception {
        var cluster = cluster();
        configure(cluster.clusterId());
        var end = Instant.now().minusSeconds(1);
        String body =
                json.writeValueAsString(
                        Map.of(
                                "reporterId",
                                "orders",
                                "policyVersion",
                                1,
                                "topologyVersion",
                                cluster.topologyVersion(),
                                "sample",
                                Map.of(
                                        "start",
                                        end.minusSeconds(10),
                                        "end",
                                        end,
                                        "offered",
                                        1900,
                                        "completed",
                                        1800,
                                        "errors",
                                        0,
                                        "p95Millis",
                                        80,
                                        "inFlight",
                                        0)));
        String path = "/api/clusters/" + cluster.clusterId() + "/read-metrics";
        api.perform(
                        post(path)
                                .header("X-Read-Metrics-Token", "wrong")
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isUnauthorized());
        api.perform(
                        post(path)
                                .header("X-Read-Metrics-Token", TOKEN)
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isAccepted());
        api.perform(
                        post(path)
                                .header("X-Read-Metrics-Token", TOKEN)
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isConflict());
        api.perform(get("/api/clusters/" + cluster.clusterId() + "/read-scaling"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("sample.offered").value(1900))
                .andExpect(jsonPath("reason").value(org.hamcrest.Matchers.containsString("HA")));
    }

    @Test
    void persistedObservationWindowSurvivesDatabaseTimestampPrecision() throws Exception {
        var cluster = cluster();
        configure(cluster.clusterId());
        var base = Instant.parse("2026-12-21T00:00:00.123456789Z");
        com.dbfleetops.ha.domain.ReadScalePolicy.Decision last = null;
        for (int second = 10; second <= 60; second += 10) {
            int time = second;
            last =
                    transaction.execute(
                            tx -> {
                                var state =
                                        em.find(
                                                com.dbfleetops.ha.domain.ReadScalingState.class,
                                                cluster.clusterId());
                                return state.getPolicy()
                                        .observe(
                                                new com.dbfleetops.ha.domain.ReadScalePolicy.Sample(
                                                        base.plusSeconds(time - 10),
                                                        base.plusSeconds(time),
                                                        1900,
                                                        1900,
                                                        0,
                                                        80.0,
                                                        0L),
                                                base.plusSeconds(time),
                                                100,
                                                50,
                                                2,
                                                2,
                                                4);
                            });
        }
        org.assertj.core.api.Assertions.assertThat(last.action())
                .isEqualTo(com.dbfleetops.ha.domain.ReadScalePolicy.Action.OUT);
    }

    @Test
    void failedScheduledBackupBlocksScalingBeforeCapacityChanges() throws Exception {
        var cluster = cluster();
        configure(cluster.clusterId());
        transaction.executeWithoutResult(
                tx -> {
                    var managed = em.find(DatabaseCluster.class, cluster.clusterId());
                    var policy =
                            new com.dbfleetops.backup.domain.BackupPolicy(
                                    managed.getPrimaryDatabaseId());
                    policy.configure(true, 3600, 7, Instant.now());
                    var job =
                            com.dbfleetops.operation.job.domain.OperationJob.create(
                                    com.dbfleetops.operation.job.domain.JobType.BACKUP,
                                    managed.getPrimaryDatabaseId(),
                                    "test",
                                    UUID.randomUUID().toString(),
                                    java.time.LocalDateTime.now());
                    em.persist(job);
                    em.flush();
                    job.start(
                            "test",
                            java.time.LocalDateTime.now(),
                            java.time.LocalDateTime.now().plusMinutes(1));
                    job.fail(java.time.LocalDateTime.now(), "BACKUP_FAILED", "백업 검증 실패");
                    policy.scheduled(job.getId(), Instant.now());
                    em.persist(policy);
                });
        var end = Instant.now().minusSeconds(1);
        api.perform(
                        post("/api/clusters/" + cluster.clusterId() + "/read-metrics")
                                .header("X-Read-Metrics-Token", TOKEN)
                                .contentType("application/json")
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "reporterId",
                                                        "orders",
                                                        "policyVersion",
                                                        1,
                                                        "topologyVersion",
                                                        cluster.topologyVersion(),
                                                        "sample",
                                                        Map.of(
                                                                "start",
                                                                end.minusSeconds(10),
                                                                "end",
                                                                end,
                                                                "offered",
                                                                1900,
                                                                "completed",
                                                                1900,
                                                                "errors",
                                                                0,
                                                                "p95Millis",
                                                                80,
                                                                "inFlight",
                                                                0)))))
                .andExpect(status().isAccepted());
        api.perform(get("/api/clusters/" + cluster.clusterId() + "/read-scaling"))
                .andExpect(jsonPath("reason").value(org.hamcrest.Matchers.containsString("백업")))
                .andExpect(jsonPath("allocated").value(0));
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
                                    com.dbfleetops.operation.workflow.application.service
                                            .OperationGuard.Kind.RESTORE,
                                    new com.dbfleetops.operation.workflow.application.service
                                            .OperationGuard.Resources(
                                            4, 4L * 1024 * 1024 * 1024, 40L * 1024 * 1024 * 1024)));
                });
        org.assertj.core.api.Assertions.assertThat(
                        admission.scaleOutBlockReason(cluster.clusterId()))
                .contains("예산");
    }

    @Test
    void enablingWithoutMeasuredCapacityIsRejected() throws Exception {
        var cluster = cluster();
        api.perform(
                        put("/api/clusters/" + cluster.clusterId() + "/read-scaling")
                                .contentType("application/json")
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "enabled",
                                                        true,
                                                        "reporterId",
                                                        "orders",
                                                        "reporterToken",
                                                        TOKEN,
                                                        "capacityPerReplica",
                                                        0,
                                                        "targetP95Millis",
                                                        50))))
                .andExpect(status().isBadRequest());
    }
}
