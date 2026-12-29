package com.dbfleetops.workload.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.ManagedHost;
import com.dbfleetops.topology.domain.ProvisioningCredential;
import com.dbfleetops.workload.domain.WorkloadRun;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

/** 인증된 호스트 Agent에만 연결 정보를 전달하고 실제 종료 확인을 작업 이력에 반영합니다. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class WorkloadAgentService {
    private final EntityManager em;
    private final AgentRepository agents;
    private final CredentialCipher cipher;
    private final WorkloadService workloads;
    private final TransactionTemplate commandTransaction;

    public WorkloadAgentService(
            EntityManager em,
            AgentRepository agents,
            CredentialCipher cipher,
            WorkloadService workloads,
            PlatformTransactionManager transactions) {
        this.em = em;
        this.agents = agents;
        this.cipher = cipher;
        this.workloads = workloads;
        this.commandTransaction = new TransactionTemplate(transactions);
        this.commandTransaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.commandTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public record Endpoint(
            String host, int port, String username, String password, String serverUuid) {}

    public record Command(
            String id,
            String clusterId,
            String hostId,
            WorkloadRun.Kind kind,
            String state,
            JsonNode spec,
            Endpoint endpoint,
            Instant deadline,
            boolean stopRequested,
            long lastSequence,
            double cpu,
            long memoryBytes,
            long storageBytes) {}

    public record Report(
            String agentToken,
            long sequence,
            String state,
            JsonNode result,
            String reason,
            boolean runtimeStopped) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Command> commands(Long agentId, String token) {
        authenticate(agentId, token);
        var ids =
                em.createQuery(
                                "select w.id from WorkloadRun w, ManagedHost h where w.hostId=h.id"
                                    + " and h.agentId=:agent and w.runtimeStopped=false order by"
                                    + " w.updatedAt",
                                String.class)
                        .setParameter("agent", agentId)
                        .setMaxResults(10)
                        .getResultList();
        var commands = new ArrayList<Command>();
        for (String id : ids) {
            var command = commandTransaction.execute(status -> command(agentId, id));
            if (command != null) commands.add(command);
        }
        return commands;
    }

    // 실행별 트랜잭션으로 Job → 클러스터 → 호스트 잠금을 모두 해제한 뒤 다음 실행을 조회합니다.
    private Command command(Long agentId, String id) {
        var run = workloads.lockRun(id);
        if (run.isRuntimeStopped()) return null;
        requireHost(agentId, run);
        var cluster = em.find(DatabaseCluster.class, run.getClusterId());
        if ("QUEUED".equals(run.getState())
                && run.getTopologyVersion() != cluster.getTopologyVersion())
            run.requestStop(Instant.now());
        run.expire(Instant.now());
        var credential = em.find(ProvisioningCredential.class, run.getCredentialRef());
        boolean stop =
                run.isStopRequested()
                        || Instant.now().isAfter(run.getDeadline())
                        || credential == null;
        var spec = workloads.parse(run.getSpecJson());
        var target = WorkloadTarget.connection(cluster, spec);
        var endpoint =
                new Endpoint(
                        target.host(),
                        target.port(),
                        stop ? "" : credential.getUsername(),
                        stop ? "" : cipher.decrypt(credential.getEncryptedPassword()),
                        target.serverUuid());
        var resources = WorkloadService.RUNNER_RESOURCES;
        return new Command(
                run.getId(),
                run.getClusterId(),
                run.getHostId(),
                run.getKind(),
                run.getState(),
                workloads.parse(run.getSpecJson()),
                endpoint,
                run.getDeadline(),
                stop,
                run.getLastSequence(),
                resources.cpu(),
                resources.memoryBytes(),
                resources.storageBytes());
    }

    public WorkloadService.View report(Long agentId, String id, Report report) {
        authenticate(agentId, report.agentToken());
        var run = workloads.lockRun(id);
        requireHost(agentId, run);
        workloads.applyReport(
                run,
                report.sequence(),
                report.state(),
                report.result(),
                report.reason(),
                report.runtimeStopped());
        return workloads.view(run);
    }

    private void requireHost(Long agentId, WorkloadRun run) {
        var host = em.find(ManagedHost.class, run.getHostId());
        if (host == null || !Objects.equals(host.getAgentId(), agentId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private void authenticate(Long agentId, String token) {
        if (token == null
                || !agents.findById(agentId).map(agent -> agent.matchesToken(token)).orElse(false))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
