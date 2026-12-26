package com.dbfleetops.ha.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.ha.domain.*;
import com.dbfleetops.topology.domain.*;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 관측 연결에는 기존 Task 연결 풀을 사용하지 않으며, 보고 기한은 Controller 시계로 판정한다. */
@Service
public class HAObservationService {
    private final EntityManager em;
    private final AgentRepository agents;
    private final CredentialCipher cipher;
    private final Clock clock;
    private final FailoverCoordinator coordinator;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final FailoverPolicy evaluator = new FailoverPolicy();

    public HAObservationService(
            EntityManager em,
            AgentRepository agents,
            CredentialCipher cipher,
            Clock clock,
            FailoverCoordinator coordinator) {
        this.em = em;
        this.agents = agents;
        this.cipher = cipher;
        this.clock = clock;
        this.coordinator = coordinator;
    }

    public record Target(
            String clusterId,
            String instanceId,
            String serverUuid,
            String runtimeId,
            String hostId,
            Long agentId,
            long topologyVersion,
            HAPolicy policy,
            String username,
            String password,
            boolean proxyAvailable) {
        @Override
        public String toString() {
            return "HA 관측 대상 " + clusterId + "/" + instanceId;
        }
    }

    public record ManagementTarget(
            String clusterId,
            String instanceId,
            String serverUuid,
            String runtimeId,
            String hostId,
            long topologyVersion,
            long policyVersion,
            String probeId,
            long timeoutMillis) {}

    public record ManagementReport(
            String clusterId,
            String instanceId,
            String serverUuid,
            long topologyVersion,
            long policyVersion,
            String probeId,
            boolean healthy) {}

    public record Snapshot(
            FailureAssessment assessment,
            Map<ObservationWindow.Path, ObservationWindow.PathState> paths,
            String clusterId,
            String primaryInstanceId,
            long topologyVersion,
            Instant sampledAt) {}

    private static class Window {
        private final Target target;
        private final ObservationWindow samples;
        private final Map<ObservationWindow.Path, Instant> issued =
                new EnumMap<>(ObservationWindow.Path.class);

        Window(Target target) {
            this.target = target;
            samples =
                    new ObservationWindow(
                            target.instanceId(), target.serverUuid(), target.topologyVersion());
        }

        boolean matches(Target other) {
            return target.instanceId().equals(other.instanceId())
                    && target.serverUuid().equals(other.serverUuid())
                    && target.topologyVersion() == other.topologyVersion()
                    && target.policy().version() == other.policy().version();
        }

        synchronized ObservationWindow.Probe issue(ObservationWindow.Path path, Instant now) {
            var previous = issued.get(path);
            if (previous != null && now.isBefore(previous.plus(target.policy().interval())))
                return null;
            issued.put(path, now);
            // SQL timeout 이후 보고 시간을 포함한다. 늦은 보고는 실패 횟수에 넣지 않는다.
            return samples.issue(path, now, now.plus(target.policy().sqlTimeout()).plusSeconds(2));
        }
    }

    @Transactional(readOnly = true)
    public List<Target> targets() {
        var result = new ArrayList<Target>();
        for (var configuration :
                em.createQuery("select h from HAConfiguration h", HAConfiguration.class)
                        .getResultList()) {
            var cluster = em.find(DatabaseCluster.class, configuration.getClusterId());
            if (cluster == null) continue;
            var instance = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
            var host = em.find(ManagedHost.class, cluster.getHostId());
            if (instance == null
                    || host == null
                    || !"FLEETOPS_MANAGED".equals(instance.getOwnership())) continue;
            var credentials =
                    em.createQuery(
                                    "select c from DatabaseCredential c where c.databaseId=:id",
                                    DatabaseCredential.class)
                            .setParameter("id", cluster.getPrimaryDatabaseId())
                            .getResultList();
            if (credentials.size() != 1) continue;
            var credential = credentials.getFirst();
            result.add(
                    new Target(
                            cluster.getId(),
                            instance.getId(),
                            instance.getServerUuid(),
                            instance.getRuntimeRef(),
                            host.getId(),
                            host.getAgentId(),
                            cluster.getTopologyVersion(),
                            configuration.policy(),
                            credential.getUsername(),
                            cipher.decrypt(credential.getEncryptedPassword()),
                            cluster.getProxyRuntimeId() != null));
        }
        return result;
    }

    public ObservationWindow.Probe issue(Target target, ObservationWindow.Path path) {
        if (path == ObservationWindow.Path.SERVICE && !target.proxyAvailable()) return null;
        var window =
                windows.compute(
                        target.clusterId(),
                        (key, current) ->
                                current != null && current.matches(target)
                                        ? current
                                        : new Window(target));
        return window.issue(path, clock.instant());
    }

    public void report(
            Target target, ObservationWindow.Probe probe, String actualUuid, boolean healthy) {
        var window = windows.get(target.clusterId());
        if (window == null || !window.matches(target)) return;
        window.samples.report(
                probe.id(),
                target.instanceId(),
                actualUuid,
                target.topologyVersion(),
                healthy,
                clock.instant());
        coordinator.record(
                target.clusterId(),
                target.policy().version(),
                evaluator.evaluate(window.samples, target.policy(), clock.instant()));
    }

    @Transactional(readOnly = true)
    public List<ManagementTarget> managementTargets(Long agentId, String token) {
        authenticate(agentId, token);
        var result = new ArrayList<ManagementTarget>();
        for (var target : targets()) {
            if (!target.agentId().equals(agentId)) continue;
            var probe = issue(target, ObservationWindow.Path.MANAGEMENT);
            if (probe != null)
                result.add(
                        new ManagementTarget(
                                target.clusterId(),
                                target.instanceId(),
                                target.serverUuid(),
                                target.runtimeId(),
                                target.hostId(),
                                target.topologyVersion(),
                                target.policy().version(),
                                probe.id(),
                                target.policy().sqlTimeout().toMillis()));
        }
        return result;
    }

    @Transactional
    public void managementReport(Long agentId, String token, ManagementReport report) {
        authenticate(agentId, token);
        var target =
                targets().stream()
                        .filter(
                                t ->
                                        t.clusterId().equals(report.clusterId())
                                                && t.agentId().equals(agentId))
                        .findFirst()
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        var window = windows.get(target.clusterId());
        if (window == null
                || !window.matches(target)
                || target.policy().version() != report.policyVersion()) return;
        window.samples.report(
                report.probeId(),
                report.instanceId(),
                report.serverUuid(),
                report.topologyVersion(),
                report.healthy(),
                clock.instant());
        coordinator.record(
                target.clusterId(),
                target.policy().version(),
                evaluator.evaluate(window.samples, target.policy(), clock.instant()));
    }

    /** 현재 Primary·토폴로지와 일치하는 관측만 제공하며 sampledAt은 평가 시각입니다. */
    @Transactional(readOnly = true)
    public Snapshot snapshot(String clusterId, HAPolicy policy) {
        var cluster = em.find(DatabaseCluster.class, clusterId);
        if (cluster == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var sampledAt = clock.instant();
        var window = windows.get(clusterId);
        if (window == null
                || window.target.policy().version() != policy.version()
                || window.target.topologyVersion() != cluster.getTopologyVersion()
                || !window.target.instanceId().equals(cluster.getPrimaryInstanceId())) {
            return new Snapshot(
                    new FailureAssessment(
                            FailureAssessment.State.UNKNOWN, "신규 관측 대기", List.of(), 0, false),
                    Map.of(),
                    clusterId,
                    cluster.getPrimaryInstanceId(),
                    cluster.getTopologyVersion(),
                    sampledAt);
        }
        var paths =
                new EnumMap<ObservationWindow.Path, ObservationWindow.PathState>(
                        ObservationWindow.Path.class);
        for (var path : ObservationWindow.Path.values())
            paths.put(path, window.samples.state(path, sampledAt, policy.freshness()));
        return new Snapshot(
                evaluator.evaluate(window.samples, policy, sampledAt),
                Map.copyOf(paths),
                clusterId,
                cluster.getPrimaryInstanceId(),
                cluster.getTopologyVersion(),
                sampledAt);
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
