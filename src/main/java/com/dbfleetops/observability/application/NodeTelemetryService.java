package com.dbfleetops.observability.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.observability.domain.NodeTelemetrySnapshot;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

/** 관리형 클러스터의 부하 관측을 저장·조회한다. 전환 제어권과 독립적이다. */
@Service
@Transactional
public class NodeTelemetryService {
    private final EntityManager em;
    private final AgentRepository agents;
    private final CredentialCipher cipher;
    private final ObjectMapper mapper;
    private static final List<String> METRICS =
            List.of(
                    "cpuPercent",
                    "memoryBytes",
                    "memoryLimitBytes",
                    "diskReadBytesPerSecond",
                    "diskWriteBytesPerSecond",
                    "selectPerSecond",
                    "connections",
                    "cpuCapacityPercent",
                    "userSelectPerSecond",
                    "activeQueries",
                    "lockWaits",
                    "hostCpuPercent",
                    "hostMemoryAvailableBytes");

    public NodeTelemetryService(
            EntityManager em,
            AgentRepository agents,
            CredentialCipher cipher,
            ObjectMapper mapper) {
        this.em = em;
        this.agents = agents;
        this.cipher = cipher;
        this.mapper = mapper;
    }

    public record Target(
            String instanceId,
            String hostId,
            String runtimeId,
            String serverUuid,
            String username,
            String password) {}

    public record View(Instant sampledAt, List<JsonNode> nodes) {}

    public List<Target> targets(Long agentId, String token) {
        authenticate(agentId, token);
        Map<String, Target> result = new LinkedHashMap<>();
        for (var cluster :
                em.createQuery("select c from DatabaseCluster c", DatabaseCluster.class)
                        .getResultList()) {
            var host = em.find(ManagedHost.class, cluster.getHostId());
            if (host == null || !Objects.equals(host.getAgentId(), agentId)) continue;
            var credentials =
                    em.createQuery(
                                    "select c from DatabaseCredential c where c.databaseId=:id",
                                    DatabaseCredential.class)
                            .setParameter("id", cluster.getPrimaryDatabaseId())
                            .getResultList();
            if (credentials.isEmpty()) continue;
            var credential = credentials.getFirst();
            for (String id : members(cluster)) {
                var instance = em.find(DatabaseInstance.class, id);
                if (instance == null
                        || !"FLEETOPS_MANAGED".equals(instance.getOwnership())
                        || !Objects.equals(instance.getHostId(), host.getId())
                        || instance.getRuntimeRef() == null) continue;
                result.put(
                        id,
                        new Target(
                                id,
                                host.getId(),
                                instance.getRuntimeRef(),
                                instance.getServerUuid(),
                                credential.getUsername(),
                                cipher.decrypt(credential.getEncryptedPassword())));
            }
        }
        return List.copyOf(result.values());
    }

    public void report(Long agentId, String token, JsonNode observation) {
        authenticate(agentId, token);
        if (observation == null || !observation.isObject()) throw bad("관측 객체가 필요합니다.");
        var instance = em.find(DatabaseInstance.class, observation.path("instanceId").asText());
        var host = instance == null ? null : em.find(ManagedHost.class, instance.getHostId());
        if (instance == null
                || host == null
                || !Objects.equals(host.getAgentId(), agentId)
                || !"FLEETOPS_MANAGED".equals(instance.getOwnership()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!Objects.equals(instance.getRuntimeRef(), observation.path("runtimeId").asText())
                || !Objects.equals(
                        instance.getServerUuid(), observation.path("serverUuid").asText()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 출처 변경");
        Instant at;
        try {
            at = Instant.parse(observation.path("observedAt").asText());
        } catch (Exception invalid) {
            throw bad("관측 시각 오류");
        }
        if (at.isBefore(Instant.now().minusSeconds(30)) || at.isAfter(Instant.now().plusSeconds(2)))
            throw bad("관측 시각 만료");
        var normalized = mapper.createObjectNode();
        normalized.put("instanceId", instance.getId());
        normalized.put("observedAt", at.toString());
        normalized.put("serverUuid", instance.getServerUuid());
        normalized.put("runtimeId", instance.getRuntimeRef());
        normalized.put("validUntil", at.plusSeconds(15).toString());
        String error = observation.path("error").asText("");
        normalized.put("error", error.substring(0, Math.min(error.length(), 2000)));
        for (String metric : METRICS) {
            var value = observation.get(metric);
            if (value == null || value.isNull()) {
                normalized.putNull(metric);
                continue;
            }
            if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0)
                throw bad("잘못된 부하 지표: " + metric);
            normalized.put(metric, value.asDouble());
        }
        var snapshot =
                em.find(
                        NodeTelemetrySnapshot.class,
                        instance.getId(),
                        jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (snapshot == null) {
            snapshot = new NodeTelemetrySnapshot(instance.getId());
            em.persist(snapshot);
        }
        if (snapshot.getObservedAt() != null && !at.isAfter(snapshot.getObservedAt()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이전 관측 보고");
        snapshot.update(at, normalized.toString());
    }

    @Transactional(readOnly = true)
    public View view(String clusterId) {
        var cluster = em.find(DatabaseCluster.class, clusterId);
        if (cluster == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var nodes = new ArrayList<JsonNode>();
        for (String id : members(cluster)) {
            var snapshot = em.find(NodeTelemetrySnapshot.class, id);
            if (snapshot == null) continue;
            try {
                nodes.add(mapper.readTree(snapshot.getObservationJson()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new IllegalStateException("부하 관측 JSON 오류", invalid);
            }
        }
        return new View(Instant.now(), nodes);
    }

    private Set<String> members(DatabaseCluster cluster) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(cluster.getPrimaryInstanceId());
        for (var replica :
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:id",
                                ReplicaDeployment.class)
                        .setParameter("id", cluster.getId())
                        .getResultList()) {
            if (!Set.of("RETIRED", "FAILED").contains(replica.getState())
                    && replica.getRuntimeId() != null) ids.add(replica.getId());
        }
        return ids;
    }

    private void authenticate(Long agentId, String token) {
        if (token == null
                || !agents.findById(agentId).map(agent -> agent.matchesToken(token)).orElse(false))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    private ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
