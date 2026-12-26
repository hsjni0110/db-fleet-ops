package com.dbfleetops.replication;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ClusterApiTest {
    @Autowired private MockMvc api;

    @Test
    void creationCapabilitiesAdvertiseAtomicPolicySupport() throws Exception {
        api.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                                "/api/ha-capabilities"))
                .andExpect(status().isOk())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.atomicClusterPolicy")
                                .value(true))
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.strategies[0]")
                                .value("LOSSLESS"))
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.strategies[1]")
                                .value("BEST_EFFORT"));
    }

    @Test
    void externalOrUnknownPrimaryCannotCreateManagedCluster() throws Exception {
        api.perform(
                        post("/api/clusters")
                                .contentType("application/json")
                                .content(
                                        """
{"requestId":"f99956e4-23d5-4711-953d-ed923a5513c5",
 "primaryInstanceId":"unknown", "readCredentialRef":"unknown",
 "minimumReplicas":2,"maximumReplicas":4}
"""))
                .andExpect(status().isConflict());
    }

    @Autowired private com.dbfleetops.agent.application.AgentService agents;
    @Autowired private com.dbfleetops.topology.adapter.ManagedHostRepository hosts;
    @Autowired private com.dbfleetops.topology.application.InstanceProvisioningService provisioning;
    @Autowired private com.dbfleetops.replication.application.ClusterService clusters;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired private jakarta.persistence.EntityManager em;

    @Test
    void registeredPrimaryCannotBeRetiredOutsideCluster() throws Exception {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "cluster-test", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        String id = java.util.UUID.randomUUID().toString();
        var instance =
                provisioning.create(
                        new com.dbfleetops.topology.application.InstanceProvisioningService.Create(
                                id,
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("orders_app", "service-test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    String uuid = java.util.UUID.randomUUID().toString();
                    em.find(com.dbfleetops.topology.domain.InstanceDeployment.class, id)
                            .available("runtime", uuid, 33060);
                    em.persist(
                            com.dbfleetops.topology.domain.DatabaseInstance.managed(
                                    id, host.getId(), "runtime", uuid));
                    em.find(
                                    com.dbfleetops.database.domain.ManagedDatabase.class,
                                    instance.databaseId())
                            .activate();
                });
        var cluster =
                clusters.create(
                        new com.dbfleetops.replication.application.ClusterService.Create(
                                java.util.UUID.randomUUID().toString(),
                                id,
                                provisioning.credential("orders_reader", "read-test-password"),
                                1,
                                4));
        api.perform(
                        post("/api/instances/" + id + "/retire")
                                .contentType("application/json")
                                .content(
                                        "{\"requestId\":\""
                                                + java.util.UUID.randomUUID()
                                                + "\",\"retainVolume\":true,\"expectedState\":\"AVAILABLE\"}"))
                .andExpect(status().isConflict());
        transaction.executeWithoutResult(
                tx ->
                        em.find(
                                        com.dbfleetops.topology.domain.DatabaseCluster.class,
                                        cluster.clusterId())
                                .promote("replacement-instance"));
        api.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                                "/api/clusters/" + cluster.clusterId()))
                .andExpect(status().isOk())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.primaryDatabaseId")
                                .value(instance.databaseId()));
    }

    @Test
    void initialHaPolicyIsAtomicAndCreationRetryDoesNotOverwriteIt() throws Exception {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "policy-test", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        String id = java.util.UUID.randomUUID().toString();
        var instance =
                provisioning.create(
                        new com.dbfleetops.topology.application.InstanceProvisioningService.Create(
                                id,
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("orders_app", "service-test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    String uuid = java.util.UUID.randomUUID().toString();
                    em.find(com.dbfleetops.topology.domain.InstanceDeployment.class, id)
                            .available("runtime", uuid, 33060);
                    em.persist(
                            com.dbfleetops.topology.domain.DatabaseInstance.managed(
                                    id, host.getId(), "runtime", uuid));
                    em.find(
                                    com.dbfleetops.database.domain.ManagedDatabase.class,
                                    instance.databaseId())
                            .activate();
                });
        String clusterId = java.util.UUID.randomUUID().toString();
        String reader = provisioning.credential("orders_reader", "read-test-password");
        String request =
                """
                {"requestId":"%s","primaryInstanceId":"%s","readCredentialRef":"%s",
                 "minimumReplicas":1,"maximumReplicas":4,
                 "haPolicy":{"enabled":false,"strategy":"BEST_EFFORT","dataLossAccepted":%s}}
                """;
        api.perform(
                        post("/api/clusters")
                                .contentType("application/json")
                                .content(request.formatted(clusterId, id, reader, false)))
                .andExpect(status().isBadRequest());
        org.assertj.core.api.Assertions.assertThat(
                        transaction.<com.dbfleetops.topology.domain.DatabaseCluster>execute(
                                tx ->
                                        em.find(
                                                com.dbfleetops.topology.domain.DatabaseCluster
                                                        .class,
                                                clusterId)))
                .isNull();
        api.perform(
                        post("/api/clusters")
                                .contentType("application/json")
                                .content(request.formatted(clusterId, id, reader, true)))
                .andExpect(status().isCreated());
        api.perform(
                        post("/api/clusters")
                                .contentType("application/json")
                                .content(request.formatted(clusterId, id, reader, true)))
                .andExpect(status().isCreated());
        api.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                                "/api/clusters/" + clusterId + "/ha"))
                .andExpect(status().isOk())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.policy.strategy")
                                .value("BEST_EFFORT"))
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.policy.enabled")
                                .value(false))
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.policy.version")
                                .value(1));
    }

    @Test
    void routingReportsRequireAgentAuthentication() throws Exception {
        api.perform(
                        post("/internal/v1/agents/1/replication/routing")
                                .contentType("application/json")
                                .content(
                                        """
{"agentToken":"invalid", "instanceId":"unknown", "topologyVersion":1,
 "applied":true,"mode":"ready","observedAt":"2026-12-14T00:00:00Z"}
"""))
                .andExpect(status().isUnauthorized());
    }
}
