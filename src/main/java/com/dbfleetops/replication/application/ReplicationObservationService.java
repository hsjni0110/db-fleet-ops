package com.dbfleetops.replication.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.replication.domain.ReplicaReadPolicy;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
@Transactional
public class ReplicationObservationService {
    private static final Set<String> OBSERVABLE =
            Set.of("CATCHING_UP", "READY", "DRAINING", "QUARANTINED");
    private final EntityManager em;
    private final AgentRepository agents;
    private final CredentialCipher cipher;
    private final ReplicaReadPolicy policy = new ReplicaReadPolicy();

    public ReplicationObservationService(
            EntityManager em, AgentRepository agents, CredentialCipher cipher) {
        this.em = em;
        this.agents = agents;
        this.cipher = cipher;
    }

    public record Target(
            String clusterId,
            long topologyVersion,
            String sourceInstanceId,
            String instanceId,
            String username,
            String password,
            String proxyRuntimeId) {}

    public record Routing(
            String clusterId,
            long topologyVersion,
            String instanceId,
            String sourceInstanceId,
            String proxyRuntimeId,
            String mode,
            Boolean primaryReady) {}

    public List<Target> targets(Long agentId, String token) {
        authenticate(agentId, token);
        var results = new ArrayList<Target>();
        for (var replica :
                em.createQuery("select r from ReplicaDeployment r", ReplicaDeployment.class)
                        .getResultList()) {
            if (!OBSERVABLE.contains(replica.getState())) {
                continue;
            }
            if ("QUARANTINED".equals(replica.getState()) && replica.getRuntimeId() == null) {
                continue;
            }
            var host = em.find(ManagedHost.class, replica.getHostId());
            if (!Objects.equals(host.getAgentId(), agentId)) {
                continue;
            }
            var cluster = em.find(DatabaseCluster.class, replica.getClusterId());
            var credential =
                    em.createQuery(
                                    "select c from DatabaseCredential c where c.databaseId=:id",
                                    DatabaseCredential.class)
                            .setParameter("id", cluster.getPrimaryDatabaseId())
                            .getSingleResult();
            results.add(
                    new Target(
                            cluster.getId(),
                            cluster.getTopologyVersion(),
                            cluster.getPrimaryInstanceId(),
                            replica.getId(),
                            credential.getUsername(),
                            cipher.decrypt(credential.getEncryptedPassword()),
                            cluster.getProxyRuntimeId()));
        }
        return results;
    }

    public Routing observe(
            Long agentId, String token, String instanceId, long version, JsonNode observation) {
        authenticate(agentId, token);
        var replica = em.find(ReplicaDeployment.class, instanceId, LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var cluster =
                em.find(
                        DatabaseCluster.class,
                        replica.getClusterId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var host = em.find(ManagedHost.class, replica.getHostId());
        if (!Objects.equals(agentId, host.getAgentId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (version != cluster.getTopologyVersion() || !OBSERVABLE.contains(replica.getState())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 대상 버전 또는 상태가 변경되었습니다.");
        }
        if (observation == null || !observation.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "복제 관측 객체가 필요합니다.");
        }
        Instant at;
        try {
            at = Instant.parse(observation.path("observedAt").asText());
        } catch (Exception invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "관측 시각이 없습니다.");
        }
        if (at.isBefore(Instant.now().minusSeconds(30))
                || at.isAfter(Instant.now().plusSeconds(2))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 시각이 허용 범위를 벗어났습니다.");
        }
        if (replica.getObservedAt() != null && !at.isAfter(replica.getObservedAt())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이전 관측 보고입니다.");
        }
        String rejection =
                "QUARANTINED".equals(replica.getState())
                        ? "격리된 사본 · 읽기 차단 유지"
                        : policy.rejection(
                                observation,
                                replica.getSourceUuid(),
                                replica.getServerUuid(),
                                Instant.now());
        replica.observe(rejection == null, rejection, observation.toString(), at);
        String mode =
                rejection != null
                        ? "maint"
                        : "DRAINING".equals(replica.getState()) ? "drain" : "ready";
        return new Routing(
                cluster.getId(),
                cluster.getTopologyVersion(),
                replica.getId(),
                cluster.getPrimaryInstanceId(),
                cluster.getProxyRuntimeId(),
                mode,
                primaryReadiness(cluster, replica, observation, at));
    }

    private Boolean primaryReadiness(
            DatabaseCluster cluster, ReplicaDeployment replica, JsonNode observation, Instant at) {
        var primary = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        if (primary == null) {
            return false;
        }
        // 이전 출처 사본의 관측은 자신의 읽기만 차단하고 새 Primary 경로를 바꾸지 않는다.
        if (!Objects.equals(replica.getSourceUuid(), primary.getServerUuid())) {
            return null;
        }
        return primary.getServerUuid().equals(observation.path("primaryUuid").asText())
                && observation.path("primaryWritable").asBoolean()
                && at.isAfter(Instant.now().minusSeconds(15));
    }

    public void routing(
            Long agentId,
            String token,
            String instanceId,
            long version,
            boolean applied,
            String mode,
            Instant at) {
        authenticate(agentId, token);
        var replica = em.find(ReplicaDeployment.class, instanceId, LockModeType.PESSIMISTIC_WRITE);
        if (replica == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var cluster =
                em.find(
                        DatabaseCluster.class,
                        replica.getClusterId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var host = em.find(ManagedHost.class, replica.getHostId());
        if (!Objects.equals(host.getAgentId(), agentId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (version != cluster.getTopologyVersion()
                || !OBSERVABLE.contains(replica.getState())
                || at == null
                || at.isBefore(Instant.now().minusSeconds(15))
                || at.isAfter(Instant.now().plusSeconds(2))
                || !Set.of("ready", "drain", "maint").contains(mode == null ? "" : mode)
                || (replica.getRoutingObservedAt() != null
                        && !at.isAfter(replica.getRoutingObservedAt()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "라우팅 결과의 대상 또는 시각이 변경되었습니다.");
        }
        String expectedMode =
                !replica.isEligible()
                        ? "maint"
                        : "DRAINING".equals(replica.getState()) ? "drain" : "ready";
        if (applied && !expectedMode.equals(mode)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "요청한 라우팅 상태와 다른 결과입니다.");
        }
        replica.routing(applied, mode, at);
    }

    private void authenticate(Long agentId, String token) {
        if (token == null
                || !agents.findById(agentId)
                        .map(agent -> agent.matchesToken(token))
                        .orElse(false)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent 인증 실패");
        }
    }
}
