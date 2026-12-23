package com.dbfleetops.topology;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProvisioningApiTest {
    @Autowired MockMvc api;

    @Autowired com.dbfleetops.agent.application.AgentService agents;
    @Autowired com.dbfleetops.topology.adapter.ManagedHostRepository hosts;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void sameRequestKeepsJobAndProvisioningIsNotAvailable() throws Exception {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "provision", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        String credential =
                api.perform(
                                post("/api/instance-credentials")
                                        .contentType("application/json")
                                        .content(
                                                "{\"username\":\"orders_app\",\"password\":\"test-service-secret\"}"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        var request =
                java.util.Map.of(
                        "requestId",
                        java.util.UUID.randomUUID().toString(),
                        "hostId",
                        host.getId(),
                        "profileId",
                        "mysql-8.4.13",
                        "databaseName",
                        "orders",
                        "credentialRef",
                        json.readTree(credential).path("credentialRef").asText());
        String body = json.writeValueAsString(request);
        var first =
                api.perform(post("/api/instances").contentType("application/json").content(body))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        var second =
                api.perform(post("/api/instances").contentType("application/json").content(body))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        org.assertj.core.api.Assertions.assertThat(json.readTree(first).path("jobId"))
                .isEqualTo(json.readTree(second).path("jobId"));
        org.assertj.core.api.Assertions.assertThat(json.readTree(first).path("state").asText())
                .isEqualTo("PROVISIONING");
        org.assertj.core.api.Assertions.assertThat(first).doesNotContain("test-service-secret");
        api.perform(
                        post("/api/instances")
                                .contentType("application/json")
                                .content(body.replace("orders\"", "changed\"")))
                .andExpect(status().isConflict());
    }

    @Autowired com.dbfleetops.topology.application.InstanceProvisioningService provisioning;
    @Autowired com.dbfleetops.operation.task.application.provided.TaskAcquisition acquisition;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired jakarta.persistence.EntityManager em;

    @Test
    void missingBudgetExposesBlockedReasonInsteadOfProvisioningForever() {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "no-budget", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        var value =
                provisioning.create(
                        new com.dbfleetops.topology.application.InstanceProvisioningService.Create(
                                java.util.UUID.randomUUID().toString(),
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("orders_app", "service-test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    var job =
                            em.find(
                                    com.dbfleetops.operation.job.domain.OperationJob.class,
                                    value.jobId());
                    job.start(
                            "test",
                            java.time.LocalDateTime.now(),
                            java.time.LocalDateTime.now().plusMinutes(2));
                    provisioning.start(job);
                });
        org.assertj.core.api.Assertions.assertThat(
                        acquisition.acquireNext(agent.agentId(), agent.agentToken()).hasTask())
                .isFalse();
        var blocked = provisioning.view(value.instanceId());
        org.assertj.core.api.Assertions.assertThat(blocked.state()).isEqualTo("BLOCKED");
        org.assertj.core.api.Assertions.assertThat(blocked.reason()).contains("예산");
    }

    @Test
    void changedTargetCannotBeActivatedByLateProvisioningResult() {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "late-provision", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        var value =
                provisioning.create(
                        new com.dbfleetops.topology.application.InstanceProvisioningService.Create(
                                java.util.UUID.randomUUID().toString(),
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("orders_app", "service-test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    var job =
                            em.find(
                                    com.dbfleetops.operation.job.domain.OperationJob.class,
                                    value.jobId());
                    var now = java.time.LocalDateTime.now();
                    job.start("test", now, now.plusMinutes(2));
                    provisioning.start(job);
                    var task =
                            em.createQuery(
                                            "select t from OperationTask t where"
                                                    + " t.operationJobId=:job",
                                            com.dbfleetops.operation.task.domain.OperationTask
                                                    .class)
                                    .setParameter("job", job.getId())
                                    .getSingleResult();
                    task.acquire(now, now.plusMinutes(2));
                    var db =
                            em.find(
                                    com.dbfleetops.database.domain.ManagedDatabase.class,
                                    value.databaseId());
                    db.changeConnection(
                            "replacement",
                            3306,
                            "orders",
                            com.dbfleetops.database.domain.DatabaseEngine.MYSQL);
                    String result =
                            "{\"verified\":true,\"runtimeId\":\"container\",\"publishedPort\":33066,\"serverUuid\":\""
                                    + java.util.UUID.randomUUID()
                                    + "\",\"instanceId\":\""
                                    + value.instanceId()
                                    + "\",\"hostId\":\""
                                    + host.getId()
                                    + "\"}";
                    task.acceptSuccessReport(
                            1, java.util.UUID.randomUUID().toString(), "fingerprint", result, now);
                    provisioning.applyTaskResult(task, true);
                });
        org.assertj.core.api.Assertions.assertThat(provisioning.view(value.instanceId()).state())
                .isEqualTo("QUARANTINED");
    }

    @Test
    void rejectsUnknownProfileBeforeCreatingResources() throws Exception {
        api.perform(
                        post("/api/instances")
                                .contentType("application/json")
                                .content(
                                        """
{"requestId":"55b4a773-48aa-4ea8-8836-55527c04f4ac","hostId":"unknown-host",
 "profileId":"arbitrary-image:latest","databaseName":"orders","credentialRef":"unknown"}
"""))
                .andExpect(status().isBadRequest());
    }

    @Autowired com.dbfleetops.database.application.DatabaseInventoryService inventory;

    private com.dbfleetops.topology.application.InstanceProvisioningService.View
            availableInstance() {
        var agent =
                agents.register(
                        new com.dbfleetops.agent.dto.RegisterAgentRequest(
                                "review", "host", "ip", "linux", "arm64", "test"));
        var host =
                hosts.save(
                        new com.dbfleetops.topology.domain.ManagedHost(
                                agent.agentId(), "daemon-" + java.util.UUID.randomUUID()));
        var value =
                provisioning.create(
                        new com.dbfleetops.topology.application.InstanceProvisioningService.Create(
                                java.util.UUID.randomUUID().toString(),
                                host.getId(),
                                "mysql-8.4.13",
                                "orders",
                                provisioning.credential("orders_app", "service-test-password")));
        transaction.executeWithoutResult(
                tx -> {
                    em.find(
                                    com.dbfleetops.topology.domain.InstanceDeployment.class,
                                    value.instanceId())
                            .available(
                                    "owned-container",
                                    java.util.UUID.randomUUID().toString(),
                                    33066);
                    em.find(
                                    com.dbfleetops.database.domain.ManagedDatabase.class,
                                    value.databaseId())
                            .activate();
                });
        return provisioning.view(value.instanceId());
    }

    @Test
    void managedConnectionCannotBeReplacedThroughInventory() {
        var value = availableInstance();
        var request =
                new com.dbfleetops.database.dto.DatabaseUpdateRequest(
                        "replacement",
                        "other-db",
                        3306,
                        "other",
                        com.dbfleetops.database.domain.DatabaseEngine.MYSQL,
                        "test",
                        null,
                        null,
                        null,
                        "other",
                        "other-password");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> inventory.update(value.databaseId(), request))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("409");
        org.assertj.core.api.Assertions.assertThat(inventory.findById(value.databaseId()).host())
                .isEqualTo(value.internalHost());
        org.assertj.core.api.Assertions.assertThat(provisioning.view(value.instanceId()).state())
                .isEqualTo("AVAILABLE");
    }

    @Test
    void mismatchedRetirementDoesNotDeactivateReplacement() {
        var value = availableInstance();
        transaction.executeWithoutResult(
                tx ->
                        em.find(
                                        com.dbfleetops.database.domain.ManagedDatabase.class,
                                        value.databaseId())
                                .changeConnection(
                                        "other-db",
                                        3306,
                                        "other",
                                        com.dbfleetops.database.domain.DatabaseEngine.MYSQL));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                provisioning.retire(
                                        value.instanceId(),
                                        java.util.UUID.randomUUID().toString(),
                                        true,
                                        "AVAILABLE"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("409");
        org.assertj.core.api.Assertions.assertThat(inventory.findById(value.databaseId()).status())
                .isEqualTo(com.dbfleetops.database.domain.DatabaseStatus.ACTIVE);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void cancellationBeforeAcquisitionRestoresAvailableAndAllowsNewRetirement(boolean assigned)
            throws Exception {
        var value = availableInstance();
        var retiring =
                provisioning.retire(
                        value.instanceId(),
                        java.util.UUID.randomUUID().toString(),
                        true,
                        "AVAILABLE");
        if (assigned)
            transaction.executeWithoutResult(
                    tx -> {
                        var job =
                                em.find(
                                        com.dbfleetops.operation.job.domain.OperationJob.class,
                                        retiring.retireJobId());
                        var now = java.time.LocalDateTime.now();
                        job.start("test", now, now.plusMinutes(2));
                        provisioning.start(job);
                    });
        api.perform(post("/api/v1/jobs/" + retiring.retireJobId() + "/safety/cancel"))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(provisioning.view(value.instanceId()).state())
                .isEqualTo("AVAILABLE");
        org.assertj.core.api.Assertions.assertThat(inventory.findById(value.databaseId()).status())
                .isEqualTo(com.dbfleetops.database.domain.DatabaseStatus.ACTIVE);
        transaction.executeWithoutResult(
                tx -> {
                    org.assertj.core.api.Assertions.assertThat(
                                    em.find(
                                                    com.dbfleetops.topology.domain
                                                            .InstanceDeployment.class,
                                                    value.instanceId())
                                            .getState())
                            .isEqualTo("AVAILABLE");
                    var tasks =
                            em.createQuery(
                                            "select t from OperationTask t where"
                                                    + " t.operationJobId=:job",
                                            com.dbfleetops.operation.task.domain.OperationTask
                                                    .class)
                                    .setParameter("job", retiring.retireJobId())
                                    .getResultList();
                    org.assertj.core.api.Assertions.assertThat(tasks)
                            .allMatch(t -> t.getExecutionAttempt() == 0);
                });
        org.assertj.core.api.Assertions.assertThat(
                        provisioning
                                .retire(
                                        value.instanceId(),
                                        java.util.UUID.randomUUID().toString(),
                                        true,
                                        "AVAILABLE")
                                .state())
                .isEqualTo("RETIRING");
    }

    @Test
    void acquiredRetirementCancellationDoesNotReactivateDatabase() throws Exception {
        var value = availableInstance();
        var retiring =
                provisioning.retire(
                        value.instanceId(),
                        java.util.UUID.randomUUID().toString(),
                        true,
                        "AVAILABLE");
        transaction.executeWithoutResult(
                tx -> {
                    var job =
                            em.find(
                                    com.dbfleetops.operation.job.domain.OperationJob.class,
                                    retiring.retireJobId());
                    var now = java.time.LocalDateTime.now();
                    job.start("test", now, now.plusMinutes(2));
                    provisioning.start(job);
                    em.createQuery(
                                    "select t from OperationTask t where t.operationJobId=:job",
                                    com.dbfleetops.operation.task.domain.OperationTask.class)
                            .setParameter("job", job.getId())
                            .getSingleResult()
                            .acquire(now, now.plusMinutes(2));
                });
        api.perform(post("/api/v1/jobs/" + retiring.retireJobId() + "/safety/cancel"))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(inventory.findById(value.databaseId()).status())
                .isEqualTo(com.dbfleetops.database.domain.DatabaseStatus.INACTIVE);
        org.assertj.core.api.Assertions.assertThat(provisioning.view(value.instanceId()).state())
                .isEqualTo("RETIRING");
    }

    @Test
    void managedMetadataUpdateKeepsIdentityAndInternalCredential() {
        var value = availableInstance();
        var before = inventory.findById(value.databaseId());
        String encrypted =
                transaction.execute(
                        tx ->
                                em.createQuery(
                                                "select c.encryptedPassword from DatabaseCredential"
                                                        + " c where c.databaseId=:id",
                                                String.class)
                                        .setParameter("id", value.databaseId())
                                        .getSingleResult());
        var request =
                new com.dbfleetops.database.dto.DatabaseUpdateRequest(
                        "renamed",
                        before.host(),
                        before.port(),
                        before.databaseName(),
                        before.engine(),
                        before.environment(),
                        "orders-service",
                        "operator",
                        "description",
                        null,
                        null,
                        before.assignedAgentId());
        org.assertj.core.api.Assertions.assertThat(
                        inventory.update(value.databaseId(), request).name())
                .isEqualTo("renamed");
        transaction.executeWithoutResult(
                tx -> {
                    org.assertj.core.api.Assertions.assertThat(
                                    em.find(
                                                    com.dbfleetops.database.domain.ManagedDatabase
                                                            .class,
                                                    value.databaseId())
                                            .getInstanceId())
                            .isEqualTo(value.instanceId());
                    org.assertj.core.api.Assertions.assertThat(
                                    em.createQuery(
                                                    "select c.encryptedPassword from"
                                                            + " DatabaseCredential c where"
                                                            + " c.databaseId=:id",
                                                    String.class)
                                            .setParameter("id", value.databaseId())
                                            .getSingleResult())
                            .isEqualTo(encrypted);
                });
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> inventory.deactivate(value.databaseId()))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("409");
    }
}
