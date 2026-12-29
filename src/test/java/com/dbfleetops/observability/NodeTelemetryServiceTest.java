package com.dbfleetops.observability;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.observability.application.NodeTelemetryService;
import com.dbfleetops.observability.domain.NodeTelemetrySnapshot;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.*;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Optional;

class NodeTelemetryServiceTest {
    @Test
    void scopesReportsAndPreservesMissingMetrics() {
        var em = mock(EntityManager.class);
        var agents = mock(AgentRepository.class);
        var agent = mock(Agent.class);
        var host = mock(ManagedHost.class);
        when(agents.findById(1L)).thenReturn(Optional.of(agent));
        when(agent.matchesToken("token")).thenReturn(true);
        when(host.getAgentId()).thenReturn(1L);
        var instance = DatabaseInstance.managed("node", "host", "runtime", "uuid");
        when(em.find(DatabaseInstance.class, "node")).thenReturn(instance);
        when(em.find(ManagedHost.class, "host")).thenReturn(host);
        var snapshot = new NodeTelemetrySnapshot("node");
        when(em.find(NodeTelemetrySnapshot.class, "node", LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(snapshot);
        var mapper = new ObjectMapper();
        var service = new NodeTelemetryService(em, agents, mock(CredentialCipher.class), mapper);
        var report =
                mapper.createObjectNode()
                        .put("instanceId", "node")
                        .put("runtimeId", "runtime")
                        .put("serverUuid", "uuid")
                        .put("observedAt", Instant.now().toString())
                        .put("cpuPercent", 0);
        report.put("password", "must-not-be-stored");
        service.report(1L, "token", report);
        assertThat(snapshot.getObservationJson())
                .contains("\"cpuPercent\":0.0", "\"selectPerSecond\":null")
                .doesNotContain("must-not-be-stored");
        assertThatThrownBy(() -> service.report(1L, "token", report))
                .isInstanceOf(ResponseStatusException.class);
        report.put("runtimeId", "other");
        assertThatThrownBy(() -> service.report(1L, "token", report))
                .isInstanceOf(ResponseStatusException.class);
        report.put("runtimeId", "runtime")
                .put("observedAt", Instant.now().toString())
                .put("cpuPercent", -1);
        assertThatThrownBy(() -> service.report(1L, "token", report))
                .isInstanceOf(ResponseStatusException.class);
        report.put("cpuPercent", 10);
        when(host.getAgentId()).thenReturn(2L);
        assertThatThrownBy(() -> service.report(1L, "token", report))
                .isInstanceOf(ResponseStatusException.class);
    }
}
