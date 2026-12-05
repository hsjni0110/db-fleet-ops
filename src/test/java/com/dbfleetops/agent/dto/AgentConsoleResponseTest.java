package com.dbfleetops.agent.dto;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.agent.domain.AgentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class AgentConsoleResponseTest {
    private final LocalDateTime heartbeat = LocalDateTime.of(2026, 12, 5, 15, 0);

    private Agent agent() {
        Agent agent = Agent.register("test", "localhost", "127.0.0.1", "Linux", "1", "token");
        ReflectionTestUtils.setField(agent, "lastHeartbeatAt", heartbeat);
        return agent;
    }

    @Test
    void freshHeartbeatIsOnline() {
        assertThat(AgentConsoleResponse.from(agent(), heartbeat.plusSeconds(59).plusNanos(999999999)).status())
                .isEqualTo(AgentStatus.ONLINE);
    }

    @Test
    void heartbeatExpiresAtExactlySixtySecondsWithoutChangingStoredState() {
        Agent agent = agent();
        AgentConsoleResponse response = AgentConsoleResponse.from(agent, heartbeat.plusSeconds(60));
        assertThat(response.status()).isEqualTo(AgentStatus.OFFLINE);
        assertThat(response.heartbeatDelaySeconds()).isEqualTo(60);
        assertThat(agent.getStatus()).isEqualTo(AgentStatus.ONLINE);
    }

    @Test
    void missingHeartbeatIsNotReportedOnline() {
        Agent agent = agent();
        ReflectionTestUtils.setField(agent, "lastHeartbeatAt", null);
        AgentConsoleResponse response = AgentConsoleResponse.from(agent, heartbeat);
        assertThat(response.status()).isEqualTo(AgentStatus.OFFLINE);
        assertThat(response.heartbeatDelaySeconds()).isNull();
    }

    @Test
    void disabledAgentStaysDisabledEvenWithExpiredHeartbeat() {
        Agent agent = agent();
        agent.disable();
        assertThat(AgentConsoleResponse.from(agent, heartbeat.plusSeconds(109)).status())
                .isEqualTo(AgentStatus.DISABLED);
    }

    @Test
    void explicitlyOfflineAgentStaysOfflineUntilHeartbeat() {
        Agent agent = agent();
        agent.markOffline();
        assertThat(AgentConsoleResponse.from(agent, heartbeat).status()).isEqualTo(AgentStatus.OFFLINE);
        agent.recordHeartbeat();
        assertThat(AgentConsoleResponse.from(agent, agent.getLastHeartbeatAt()).status())
                .isEqualTo(AgentStatus.ONLINE);
    }

    @Test
    void newHeartbeatRestoresOnlineAfterExpiry() {
        Agent agent = agent();
        assertThat(AgentConsoleResponse.from(agent, heartbeat.plusSeconds(109)).status())
                .isEqualTo(AgentStatus.OFFLINE);
        agent.recordHeartbeat();
        assertThat(AgentConsoleResponse.from(agent, agent.getLastHeartbeatAt()).status())
                .isEqualTo(AgentStatus.ONLINE);
    }

    @Test
    void clockBeforeHeartbeatDoesNotProduceNegativeDelay() {
        AgentConsoleResponse response = AgentConsoleResponse.from(agent(), heartbeat.minusSeconds(1));
        assertThat(response.status()).isEqualTo(AgentStatus.ONLINE);
        assertThat(response.heartbeatDelaySeconds()).isZero();
    }
}
