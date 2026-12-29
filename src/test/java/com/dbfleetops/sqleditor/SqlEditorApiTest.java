package com.dbfleetops.sqleditor;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.operation.workflow.domain.*;
import com.dbfleetops.sqleditor.domain.SqlExecution;
import com.dbfleetops.topology.domain.*;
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

@SpringBootTest(
        properties = "SQL_EDITOR_ACCESS_TOKEN=sql-editor-test-key-with-at-least-32-characters")
@AutoConfigureMockMvc
class SqlEditorApiTest {
    private static final String KEY = "sql-editor-test-key-with-at-least-32-characters";
    @Autowired MockMvc mvc;
    @Autowired EntityManager em;
    @Autowired ObjectMapper json;
    @Autowired CredentialCipher cipher;
    @Autowired PlatformTransactionManager transactions;

    record Fixture(
            Long databaseId,
            String instanceId,
            String serverUuid,
            String hostId,
            String clusterId,
            Long agentId,
            String token) {}

    @Test
    void requiresOperatorKeyForAllPublicOperations() throws Exception {
        mvc.perform(get("/api/sql-editor/targets")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/sql-editor/executions/missing")).andExpect(status().isUnauthorized());
        mvc.perform(
                        post("/api/sql-editor/executions")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void fixesTargetEncryptsSqlAndRejectsDuplicateMutation() throws Exception {
        var f = fixture();
        var id = UUID.randomUUID().toString();
        execute(f, id, "SELECT 'secret-value'").andExpect(status().isOk());
        execute(f, id, "SELECT 'secret-value'").andExpect(status().isOk());
        execute(f, id, "SELECT 2").andExpect(status().isConflict());
        execute(f, UUID.randomUUID().toString(), "SELECT 3").andExpect(status().isConflict());
        var saved = em.find(SqlExecution.class, id);
        assertThat(saved.getEncryptedSql()).doesNotContain("secret-value");
        assertThat(cipher.decrypt(saved.getEncryptedSql())).isEqualTo("SELECT 'secret-value'");
        var command = commands(f).get(0);
        assertThat(command.path("instanceId").asText()).isEqualTo(f.instanceId());
        assertThat(command.path("sql").asText()).isEqualTo("SELECT 'secret-value'");
        var other = fixture();
        assertThat(commands(other).toString()).doesNotContain(id);
        report(other, id, 1, "SUCCEEDED", true).andExpect(status().isForbidden());
    }

    @Test
    void retainsUnknownReservationAndIgnoresOldReports() throws Exception {
        var f = fixture();
        var id = UUID.randomUUID().toString();
        execute(f, id, "SELECT 1").andExpect(status().isOk());
        report(f, id, 2, "REQUIRES_INSPECTION", false).andExpect(status().isOk());
        report(f, id, 1, "SUCCEEDED", true).andExpect(status().isOk());
        assertThat(em.find(OperationReservation.class, id)).isNotNull();
        report(f, id, 3, "SUCCEEDED", true).andExpect(status().isOk());
        assertThat(em.find(OperationReservation.class, id)).isNull();
        assertThat(em.find(ServiceAccountPolicy.class, f.databaseId()).isCompatible()).isTrue();
        assertThat(em.find(SqlExecution.class, id).getEncryptedResult()).doesNotContain("TRIGGER");
        report(f, id, 4, "FAILED", true).andExpect(status().isOk());
        assertThat(em.find(SqlExecution.class, id).getState()).isEqualTo("SUCCEEDED");
    }

    @Test
    void suppressesSqlAfterTopologyDrift() throws Exception {
        var f = fixture();
        var id = UUID.randomUUID().toString();
        execute(f, id, "SELECT 1").andExpect(status().isOk());
        new TransactionTemplate(transactions)
                .executeWithoutResult(s -> em.find(DatabaseCluster.class, f.clusterId()).changed());
        var command = commands(f).get(0);
        assertThat(command.path("sql").asText()).isEmpty();
        assertThat(command.path("deadline").asText()).isEqualTo("1970-01-01T00:00:00Z");
    }

    @Test
    void refusesConcurrentTransition() throws Exception {
        var f = fixture();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        s ->
                                em.persist(
                                        new OperationReservation(
                                                UUID.randomUUID().toString(),
                                                f.hostId(),
                                                f.instanceId(),
                                                OperationKind.TRANSITION,
                                                ResourceRequirements.NONE)));
        execute(f, UUID.randomUUID().toString(), "SELECT 1").andExpect(status().isConflict());
    }

    @Test
    void changedGrantsInvalidatePreviouslyPreparedTransitionVersion() throws Exception {
        var f = fixture();
        long before = em.find(DatabaseCluster.class, f.clusterId()).getTopologyVersion();
        String id = UUID.randomUUID().toString();
        execute(f, id, "GRANT TRIGGER ON app.orders TO service").andExpect(status().isOk());
        report(f, id, 1, "SUCCEEDED", true).andExpect(status().isOk());
        assertThat(em.find(DatabaseCluster.class, f.clusterId()).getTopologyVersion())
                .isGreaterThan(before);
    }

    @Test
    void preflightFailurePreservesPolicyAndUnknownDoesNotStarveOtherDatabases() throws Exception {
        var f = fixture();
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        s -> {
                            var policy = new ServiceAccountPolicy(f.databaseId());
                            policy.observed("previous", "[\"baseline\"]", true);
                            em.persist(policy);
                        });
        String id = UUID.randomUUID().toString();
        execute(f, id, "SELECT 1").andExpect(status().isOk());
        mvc.perform(
                        post("/internal/v1/agents/{agent}/sql-editor/{id}/reports", f.agentId(), id)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "agentToken",
                                                        f.token(),
                                                        "sequence",
                                                        1,
                                                        "state",
                                                        "FAILED",
                                                        "runtimeStopped",
                                                        true,
                                                        "result",
                                                        Map.of("executionStarted", false)))))
                .andExpect(status().isOk());
        assertThat(em.find(ServiceAccountPolicy.class, f.databaseId()).getGrantsJson())
                .isEqualTo("[\"baseline\"]");
        String unknown = UUID.randomUUID().toString();
        execute(f, unknown, "SELECT 2").andExpect(status().isOk());
        report(f, unknown, 1, "REQUIRES_INSPECTION", false).andExpect(status().isOk());
        assertThat(commands(f).toString()).doesNotContain(unknown);
        assertThat(em.find(OperationReservation.class, unknown)).isNotNull();
    }

    @Test
    void rejectsStaleDisplayedPrimaryWithoutCreatingExecutionOrReservation() throws Exception {
        var f = fixture();
        var shown = json.readTree(mvc.perform(get("/api/sql-editor/targets")
                        .header("X-SQL-Editor-Key", KEY)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(shown.toString()).contains(f.instanceId(), f.serverUuid());
        var nextId = UUID.randomUUID().toString();
        var nextUuid = UUID.randomUUID().toString();
        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            var previous = em.find(InstanceDeployment.class, f.instanceId());
            var next = new InstanceDeployment(nextId, f.hostId(), "profile",
                    previous.getCredentialRef(), f.databaseId(), 1L);
            next.available("new-runtime", nextUuid, 3306);
            em.persist(next);
            em.persist(DatabaseInstance.managed(nextId, f.hostId(), "new-runtime", nextUuid));
            em.find(ManagedDatabase.class, f.databaseId()).linkInstance(nextId);
            em.find(DatabaseCluster.class, f.clusterId()).promote(nextId);
        });
        var staleId = UUID.randomUUID().toString();
        execute(f, staleId, "SELECT 1").andExpect(status().isConflict());
        assertThat(em.find(SqlExecution.class, staleId)).isNull();
        assertThat(em.find(OperationReservation.class, staleId)).isNull();
        assertThat(commands(f).toString()).doesNotContain(staleId);
        var current = new Fixture(f.databaseId(), nextId, nextUuid, f.hostId(),
                f.clusterId(), f.agentId(), f.token());
        var acceptedId = UUID.randomUUID().toString();
        var response = execute(current, acceptedId, "SELECT 1").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(response).path("instanceId").asText()).isEqualTo(nextId);
        assertThat(json.readTree(response).path("serverUuid").asText()).isEqualTo(nextUuid);
        execute(f, acceptedId, "SELECT 1").andExpect(status().isConflict());
        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            em.find(ManagedDatabase.class, f.databaseId()).linkInstance(f.instanceId());
            em.find(DatabaseCluster.class, f.clusterId()).promote(f.instanceId());
        });
        assertThat(execute(current, acceptedId, "SELECT 1").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).isEqualTo(response);
    }

    @Test
    void requiresBothTargetPreconditionsAndRejectsUuidDrift() throws Exception {
        var f = fixture();
        for (String missing : List.of("expectedInstanceId", "expectedServerUuid")) {
            var id = UUID.randomUUID().toString();
            var body = new HashMap<String, Object>(Map.of("requestId", id,
                    "databaseId", f.databaseId(), "sql", "SELECT 1",
                    "expectedInstanceId", f.instanceId(), "expectedServerUuid", f.serverUuid()));
            body.remove(missing);
            mvc.perform(post("/api/sql-editor/executions").header("X-SQL-Editor-Key", KEY)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
            assertThat(em.find(SqlExecution.class, id)).isNull();
            assertThat(em.find(OperationReservation.class, id)).isNull();
        }
        new TransactionTemplate(transactions).executeWithoutResult(s ->
                em.find(InstanceDeployment.class, f.instanceId())
                        .available("replacement-runtime", UUID.randomUUID().toString(), 3306));
        var id = UUID.randomUUID().toString();
        execute(f, id, "SELECT 1").andExpect(status().isConflict());
        assertThat(em.find(SqlExecution.class, id)).isNull();
        assertThat(em.find(OperationReservation.class, id)).isNull();
    }

    private org.springframework.test.web.servlet.ResultActions execute(
            Fixture f, String id, String sql) throws Exception {
        return mvc.perform(
                post("/api/sql-editor/executions")
                        .header("X-SQL-Editor-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        Map.of(
                                                "requestId",
                                                id,
                                                "databaseId",
                                                f.databaseId(),
                                                "expectedInstanceId",
                                                f.instanceId(),
                                                "expectedServerUuid",
                                                f.serverUuid(),
                                                "sql",
                                                sql))));
    }

    private JsonNode commands(Fixture f) throws Exception {
        return json.readTree(
                mvc.perform(
                                post("/internal/v1/agents/{id}/sql-editor/commands", f.agentId())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        Map.of("agentToken", f.token()))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
    }

    private org.springframework.test.web.servlet.ResultActions report(
            Fixture f, String id, long sequence, String state, boolean stopped) throws Exception {
        return mvc.perform(
                post("/internal/v1/agents/{agent}/sql-editor/{id}/reports", f.agentId(), id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        Map.of(
                                                "agentToken",
                                                f.token(),
                                                "sequence",
                                                sequence,
                                                "state",
                                                state,
                                                "runtimeStopped",
                                                stopped,
                                                "result",
                                                Map.of(
                                                        "serviceGrants",
                                                        List.of(
                                                                "GRANT TRIGGER ON `app`.`orders` TO"
                                                                        + " `service`@`%`"),
                                                        "haCompatible",
                                                        true)))));
    }

    private Fixture fixture() {
        return new TransactionTemplate(transactions)
                .execute(
                        s -> {
                            String token = UUID.randomUUID().toString();
                            var agent =
                                    Agent.register(
                                            "sql-test",
                                            "host",
                                            "127.0.0.1",
                                            "Linux",
                                            "test",
                                            token);
                            em.persist(agent);
                            em.flush();
                            var host = new ManagedHost(agent.getId(), UUID.randomUUID().toString());
                            em.persist(host);
                            var db =
                                    ManagedDatabase.register(
                                            new DatabaseRegistration(
                                                    "SQL fixture",
                                                    "localhost",
                                                    3306,
                                                    "app",
                                                    DatabaseEngine.MYSQL,
                                                    "test",
                                                    "test",
                                                    "test",
                                                    null));
                            em.persist(db);
                            em.flush();
                            var credential =
                                    new ProvisioningCredential(
                                            "service", cipher.encrypt("fixture-password"));
                            em.persist(credential);
                            String instanceId = UUID.randomUUID().toString();
                            String uuid = UUID.randomUUID().toString();
                            var deployment =
                                    new InstanceDeployment(
                                            instanceId,
                                            host.getId(),
                                            "profile",
                                            credential.getId(),
                                            db.getId(),
                                            1L);
                            deployment.available("fixture-runtime", uuid, 3306);
                            em.persist(deployment);
                            em.persist(
                                    DatabaseInstance.managed(
                                            instanceId, host.getId(), "fixture-runtime", uuid));
                            db.linkInstance(instanceId);
                            var cluster =
                                    new DatabaseCluster(
                                            UUID.randomUUID().toString(),
                                            deployment,
                                            "reader",
                                            1,
                                            3);
                            em.persist(cluster);
                            return new Fixture(
                                    db.getId(),
                                    instanceId,
                                    uuid,
                                    host.getId(),
                                    cluster.getId(),
                                    agent.getId(),
                                    token);
                        });
    }
}
