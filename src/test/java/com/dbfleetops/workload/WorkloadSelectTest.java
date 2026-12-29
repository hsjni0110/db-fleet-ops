package com.dbfleetops.workload;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.workload.application.WorkloadSpecValidator;
import com.dbfleetops.workload.application.WorkloadTarget;
import com.dbfleetops.workload.domain.WorkloadRun.Kind;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;

class WorkloadSelectTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void readSpecDoesNotRequireInsertRulesOrTriggerFingerprint() throws Exception {
        var spec =
                json.readTree(
                        """
{"operation":"SELECT","databaseName":"orders","target":"READ_ENDPOINT","query":"SELECT COUNT(*) FROM orders","queryTimeoutSeconds":30,
 "options":{"concurrency":2,"tps":10,"durationSeconds":5,"rowsPerTransaction":1,"seed":1}}
""");
        assertThatCode(() -> WorkloadSpecValidator.validate(spec, Kind.PREVIEW))
                .doesNotThrowAnyException();
        ((com.fasterxml.jackson.databind.node.ObjectNode) spec).put("queryTimeoutSeconds", 31);
        assertThatThrownBy(() -> WorkloadSpecValidator.validate(spec, Kind.PREVIEW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void replicaMustBelongToClusterAndMatchSnapshot() throws Exception {
        var em = mock(EntityManager.class);
        var cluster = mock(DatabaseCluster.class);
        when(cluster.getId()).thenReturn("cluster");
        when(cluster.getHostId()).thenReturn("host");
        var replica = mock(ReplicaDeployment.class);
        when(em.find(ReplicaDeployment.class, "replica")).thenReturn(replica);
        when(replica.getId()).thenReturn("replica");
        when(replica.getClusterId()).thenReturn("cluster");
        when(replica.getHostId()).thenReturn("host");
        when(replica.getState()).thenReturn("READY");
        when(replica.getServerUuid()).thenReturn("uuid");
        var spec =
                json.readTree(
                        "{\"operation\":\"SELECT\",\"target\":\"REPLICA\",\"replicaInstanceId\":\"replica\",\"replicaServerUuid\":\"uuid\"}");
        assertThatCode(() -> WorkloadTarget.validate(em, cluster, spec)).doesNotThrowAnyException();
        var target = WorkloadTarget.connection(cluster, spec);
        assertThat(target.host()).isEqualTo("fleetops-db-replica");
        assertThat(target.serverUuid()).isEqualTo("uuid");
        when(replica.getServerUuid()).thenReturn("replacement");
        assertThatThrownBy(() -> WorkloadTarget.validate(em, cluster, spec))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        when(replica.getServerUuid()).thenReturn("uuid");
        when(replica.getClusterId()).thenReturn("other");
        assertThatThrownBy(() -> WorkloadTarget.validate(em, cluster, spec))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void readEndpointDoesNotFallBackToWriteEndpoint() throws Exception {
        var cluster = mock(DatabaseCluster.class);
        when(cluster.getId()).thenReturn("cluster");
        assertThat(
                        WorkloadTarget.connection(
                                        cluster,
                                        json.readTree(
                                                "{\"operation\":\"SELECT\",\"target\":\"READ_ENDPOINT\"}"))
                                .port())
                .isEqualTo(3307);
        assertThat(
                        WorkloadTarget.connection(
                                        cluster,
                                        json.readTree(
                                                "{\"operation\":\"SELECT\",\"target\":\"WRITE_ENDPOINT\"}"))
                                .port())
                .isEqualTo(3306);
    }
}
