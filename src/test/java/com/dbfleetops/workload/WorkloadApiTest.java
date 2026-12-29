package com.dbfleetops.workload;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.workflow.domain.*;
import com.dbfleetops.topology.domain.*;
import com.dbfleetops.workload.domain.WorkloadRun;
import com.fasterxml.jackson.databind.*;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

@SpringBootTest
@AutoConfigureMockMvc
class WorkloadApiTest {
    private static final AtomicLong DATABASE_IDS = new AtomicLong(700000);
    @Autowired MockMvc mvc;
    @Autowired EntityManager em;
    @Autowired ObjectMapper json;
    @Autowired CredentialCipher cipher;
    @Autowired PlatformTransactionManager transactions;

    record Fixture(String clusterId, String hostId, Long agentId, String token) {}

    @Test
    void refusesUnbudgetedRunner() throws Exception {
        var fixture = fixture(false);
        mvc.perform(
                        post("/api/workloads/inspect")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(fixture, UUID.randomUUID().toString(), "{}")))
                .andExpect(status().isConflict());
    }

    @Test
    void scopesCommandsToOwningAgentAndNeverExposesCredentialsInPublicView() throws Exception {
        var owner = fixture(true);
        var other = fixture(true);
        var run = inspect(owner, UUID.randomUUID().toString());
        String ownerCommands =
                mvc.perform(
                                post("/internal/v1/agents/{id}/workloads/commands", owner.agentId())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        Map.of("agentToken", owner.token()))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(ownerCommands)
                .contains(
                        "test-service-user",
                        "test-password",
                        "fleetops-proxy-" + owner.clusterId());
        var foreign = commands(other);
        assertThat(foreign.findValuesAsText("id")).doesNotContain(run.path("id").asText());
        assertThat(run.toString()).doesNotContain("test-password", "endpoint");
        mvc.perform(
                        post(
                                        "/internal/v1/agents/{agent}/workloads/{id}/reports",
                                        other.agentId(),
                                        run.path("id").asText())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "agentToken",
                                                        other.token(),
                                                        "sequence",
                                                        1,
                                                        "state",
                                                        "SUCCEEDED",
                                                        "runtimeStopped",
                                                        true,
                                                        "result",
                                                        Map.of()))))
                .andExpect(status().isForbidden());
    }

    @Test
    void idempotencyAndOldReportsDoNotReplayOrReleaseAnActiveRunner() throws Exception {
        var owner = fixture(true);
        String id = UUID.randomUUID().toString();
        var run = inspect(owner, id);
        assertThat(run.path("runtimeStopped").asBoolean()).isFalse();
        assertThat(inspect(owner, id).path("jobId")).isEqualTo(run.path("jobId"));
        mvc.perform(
                        post("/api/workloads/inspect")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(owner, UUID.randomUUID().toString(), "{}")))
                .andExpect(status().isConflict());
        report(owner, id, 2, "RUNNING", false, "{}");
        report(owner, id, 1, "SUCCEEDED", true, "{}");
        assertThat(em.find(OperationReservation.class, id)).isNotNull();
        assertThat(em.find(WorkloadRun.class, id).getState()).isEqualTo("RUNNING");
        report(owner, id, 3, "SUCCEEDED", true, "{\"databases\":[\"app\"]}");
        assertThat(em.find(OperationReservation.class, id)).isNull();
        mvc.perform(get("/api/workloads/{id}", id))
                .andExpect(status().isOk())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.runtimeStopped")
                                .value(true));
        report(owner, id, 4, "RUNNING", false, "{}");
        assertThat(em.find(WorkloadRun.class, id).getState()).isEqualTo("SUCCEEDED");
        assertThat(commands(owner).findValuesAsText("id")).doesNotContain(id);
    }

    @Test
    void startUsesOnlySuccessfulPreviewAndHasNoAutomaticRetry() throws Exception {
        var owner = fixture(true);
        String previewId = UUID.randomUUID().toString();
        String spec =
                """
{"databaseName":"app","tableName":"orders","fingerprint":"schema-v1","rules":[],
 "options":{"concurrency":4,"tps":100,"durationSeconds":30,"rowsPerTransaction":1,"seed":42}}
""";
        mvc.perform(
                        post("/api/workloads/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(owner, previewId, spec)))
                .andExpect(status().isOk());
        String id = UUID.randomUUID().toString();
        String start = json.writeValueAsString(Map.of("requestId", id, "previewId", previewId));
        mvc.perform(
                        post("/api/workloads/start")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(start))
                .andExpect(status().isConflict());
        report(
                owner,
                previewId,
                1,
                "SUCCEEDED",
                true,
                "{\"blockedReasons\":[],\"schema\":{\"fingerprint\":\"schema-v1\"}}");
        var result =
                json.readTree(
                        mvc.perform(
                                        post("/api/workloads/start")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(start))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        var job = em.find(OperationJob.class, result.path("jobId").longValue());
        assertThat(job.hasRemainingRetries()).isFalse();
        assertThat(new ExpiredJobRule().decide(job, List.of()))
                .isEqualTo(ExpiredJobRule.Decision.TIMEOUT);
        mvc.perform(post("/api/workloads/{id}/stop", id)).andExpect(status().isOk());
        assertThat(commands(owner).get(0).path("stopRequested").asBoolean()).isTrue();
        assertThat(commands(owner).get(0).path("endpoint").path("password").asText()).isEmpty();
        assertThat(em.find(OperationReservation.class, id)).isNotNull();
    }

    @Test
    void rejectsTopologyChangeAfterPreviewAndUnsupportedLimits() throws Exception {
        var owner = fixture(true);
        String spec =
                """
{"databaseName":"app","tableName":"orders","fingerprint":"schema-v1","rules":[],
 "options":{"concurrency":33,"tps":100,"durationSeconds":30,"rowsPerTransaction":1,"seed":42}}
""";
        mvc.perform(
                        post("/api/workloads/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(owner, UUID.randomUUID().toString(), spec)))
                .andExpect(status().isBadRequest());
        String id = UUID.randomUUID().toString();
        mvc.perform(
                        post("/api/workloads/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(owner, id, spec.replace("33", "4"))))
                .andExpect(status().isOk());
        report(
                owner,
                id,
                1,
                "SUCCEEDED",
                true,
                "{\"blockedReasons\":[],\"schema\":{\"fingerprint\":\"schema-v1\"}}");
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        status -> em.find(DatabaseCluster.class, owner.clusterId()).changed());
        mvc.perform(
                        post("/api/workloads/start")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "requestId",
                                                        UUID.randomUUID().toString(),
                                                        "previewId",
                                                        id))))
                .andExpect(status().isConflict());
    }

    private JsonNode inspect(Fixture fixture, String id) throws Exception {
        return json.readTree(
                mvc.perform(
                                post("/api/workloads/inspect")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(request(fixture, id, "{}")))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
    }

    private String request(Fixture fixture, String id, String spec) throws Exception {
        return json.writeValueAsString(
                Map.of(
                        "requestId",
                        id,
                        "clusterId",
                        fixture.clusterId(),
                        "spec",
                        json.readTree(spec)));
    }

    private JsonNode commands(Fixture fixture) throws Exception {
        return json.readTree(
                mvc.perform(
                                post(
                                                "/internal/v1/agents/{id}/workloads/commands",
                                                fixture.agentId())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        Map.of("agentToken", fixture.token()))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
    }

    private void report(
            Fixture fixture, String id, int sequence, String state, boolean stopped, String result)
            throws Exception {
        mvc.perform(
                        post(
                                        "/internal/v1/agents/{agent}/workloads/{id}/reports",
                                        fixture.agentId(),
                                        id)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "agentToken",
                                                        fixture.token(),
                                                        "sequence",
                                                        sequence,
                                                        "state",
                                                        state,
                                                        "runtimeStopped",
                                                        stopped,
                                                        "result",
                                                        json.readTree(result)))))
                .andExpect(status().isOk());
    }

    @Test
    void selectPreviewBindsSqlAndUsesReadAccountOnSelectedEndpoint() throws Exception {
        var owner = fixture(true);
        String previewId = UUID.randomUUID().toString();
        String spec =
                """
{"operation":"SELECT","databaseName":"app","target":"READ_ENDPOINT","query":"SELECT COUNT(*) FROM orders","queryTimeoutSeconds":10,
"options":{"concurrency":2,"tps":10,"durationSeconds":5,"rowsPerTransaction":1,"seed":1}}
""";
        mvc.perform(
                        post("/api/workloads/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(request(owner, previewId, spec)))
                .andExpect(status().isOk());
        var command = commands(owner).get(0);
        assertThat(command.path("endpoint").path("username").asText()).isEqualTo("test-reader");
        assertThat(command.path("endpoint").path("port").asInt()).isEqualTo(3307);
        report(
                owner,
                previewId,
                1,
                "SUCCEEDED",
                true,
                "{\"blockedReasons\":[],\"sql\":\"SELECT COUNT(*) FROM orders\"}");
        mvc.perform(
                        post("/api/workloads/start")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "requestId",
                                                        UUID.randomUUID().toString(),
                                                        "previewId",
                                                        previewId))))
                .andExpect(status().isOk());
        var running = commands(owner).get(0);
        assertThat(running.path("spec").path("query").asText())
                .isEqualTo("SELECT COUNT(*) FROM orders");
        assertThat(running.path("endpoint").path("port").asInt()).isEqualTo(3307);
    }

    private Fixture fixture(boolean budget) {
        return new TransactionTemplate(transactions)
                .execute(status -> fixtureInTransaction(budget));
    }

    private Fixture fixtureInTransaction(boolean budget) {
        String token = UUID.randomUUID().toString();
        var agent = Agent.register("workload-test", "host", "127.0.0.1", "Linux", "test", token);
        em.persist(agent);
        em.flush();
        var host = new ManagedHost(agent.getId(), UUID.randomUUID().toString());
        if (budget) host.setBudget(2, 1024L * 1024 * 1024, 1024L * 1024 * 1024);
        em.persist(host);
        long databaseId = DATABASE_IDS.incrementAndGet();
        var credential =
                new ProvisioningCredential("test-service-user", cipher.encrypt("test-password"));
        em.persist(credential);
        var primary =
                new InstanceDeployment(
                        UUID.randomUUID().toString(),
                        host.getId(),
                        "profile",
                        credential.getId(),
                        databaseId,
                        1L);
        em.persist(primary);
        var reader = new ProvisioningCredential("test-reader", cipher.encrypt("reader-password"));
        em.persist(reader);
        var cluster =
                new DatabaseCluster(UUID.randomUUID().toString(), primary, reader.getId(), 1, 3);
        cluster.routingReady("proxy", 3306, 3307);
        em.persist(cluster);
        em.persist(
                new DatabaseCredential(
                        databaseId, "fleetops_admin", cipher.encrypt("admin-must-not-leak")));
        em.flush();
        return new Fixture(cluster.getId(), host.getId(), agent.getId(), token);
    }
}
