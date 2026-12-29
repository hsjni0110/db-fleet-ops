package com.dbfleetops.workload.application;

import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Objects;
import java.util.Set;

/** 요청한 접속 경로만 사용하며 특정 Replica의 신원과 클러스터 소속을 검증합니다. */
public final class WorkloadTarget {
    private WorkloadTarget() {}

    public record Connection(String host, int port, String serverUuid) {}

    public static void validate(EntityManager em, DatabaseCluster cluster, JsonNode spec) {
        if (!"SELECT".equals(spec.path("operation").asText())) return;
        if (!"REPLICA".equals(spec.path("target").asText())) return;
        var replica = em.find(ReplicaDeployment.class, spec.path("replicaInstanceId").asText());
        if (replica == null
                || !Objects.equals(cluster.getId(), replica.getClusterId())
                || !Objects.equals(cluster.getHostId(), replica.getHostId())
                || Objects.equals(cluster.getPrimaryInstanceId(), replica.getId())
                || !Set.of("READY", "CATCHING_UP").contains(replica.getState())
                || !Objects.equals(
                        replica.getServerUuid(), spec.path("replicaServerUuid").asText()))
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "선택한 Replica의 구성 또는 신원이 변경됐습니다.");
    }

    public static Connection connection(DatabaseCluster cluster, JsonNode spec) {
        if ("SELECT".equals(spec.path("operation").asText())) {
            if ("REPLICA".equals(spec.path("target").asText()))
                return new Connection(
                        "fleetops-db-" + spec.path("replicaInstanceId").asText(),
                        3306,
                        spec.path("replicaServerUuid").asText());
            if ("READ_ENDPOINT".equals(spec.path("target").asText()))
                return new Connection("fleetops-proxy-" + cluster.getId(), 3307, "");
        }
        return new Connection("fleetops-proxy-" + cluster.getId(), 3306, "");
    }
}
