package com.dbfleetops.sqleditor.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.sqleditor.domain.SqlExecution;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

/** 소유 호스트의 인증된 Agent에게만 실행 명령과 민감한 SQL을 전달합니다. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class SqlEditorAgentService {
    private final EntityManager em;
    private final AgentRepository agents;
    private final SqlEditorService editor;
    private final TransactionTemplate transaction;

    public SqlEditorAgentService(
            EntityManager em,
            AgentRepository agents,
            SqlEditorService editor,
            PlatformTransactionManager manager) {
        this.em = em;
        this.agents = agents;
        this.editor = editor;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Command(
            String id,
            String hostId,
            String instanceId,
            String runtimeId,
            String serverUuid,
            String databaseName,
            String serviceUsername,
            String sql,
            Instant deadline,
            long lastSequence) {}

    public record Report(
            String agentToken,
            long sequence,
            String state,
            boolean runtimeStopped,
            JsonNode result) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Command> commands(Long agentId, String token) {
        authenticate(agentId, token);
        var ids =
                em.createQuery(
                                "select e.id from SqlExecution e, ManagedHost h where e.hostId=h.id"
                                        + " and h.agentId=:agent and e.runtimeStopped=false and"
                                        + " e.state<>'REQUIRES_INSPECTION' order by e.createdAt",
                                String.class)
                        .setParameter("agent", agentId)
                        .setMaxResults(100)
                        .getResultList();
        var commands = new ArrayList<Command>();
        for (var id : ids) {
            var command = transaction.execute(status -> command(agentId, id));
            if (command != null) commands.add(command);
        }
        return commands;
    }

    private Command command(Long agentId, String id) {
        var execution = editor.lock(id);
        requireHost(agentId, execution);
        if (execution.isRuntimeStopped()) return null;
        boolean current = editor.targetCurrent(execution);
        var deadline = current ? execution.getDeadline() : Instant.EPOCH;
        boolean expired = Instant.now().isAfter(deadline);
        return new Command(
                execution.getId(),
                execution.getHostId(),
                execution.getInstanceId(),
                execution.getRuntimeId(),
                execution.getServerUuid(),
                execution.getDatabaseName(),
                execution.getServiceUsername(),
                expired ? "" : editor.sql(execution),
                deadline,
                execution.getLastSequence());
    }

    public void report(Long agentId, String id, Report report) {
        authenticate(agentId, report.agentToken());
        var execution = editor.lock(id);
        requireHost(agentId, execution);
        if ("RUNNING".equals(report.state()) && !editor.targetCurrent(execution))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SQL 실행 대상이 변경됐습니다.");
        editor.report(
                execution,
                report.sequence(),
                report.state(),
                report.runtimeStopped(),
                report.result());
    }

    private void requireHost(Long agentId, SqlExecution execution) {
        var host = em.find(ManagedHost.class, execution.getHostId());
        if (host == null || !Objects.equals(host.getAgentId(), agentId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private void authenticate(Long agentId, String token) {
        if (token == null
                || !agents.findById(agentId).map(agent -> agent.matchesToken(token)).orElse(false))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
