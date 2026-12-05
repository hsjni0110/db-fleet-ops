package com.dbfleetops.agent.dto;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.agent.domain.AgentStatus;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

public record AgentConsoleResponse(
        Long agentId,
        String agentName,
        String hostname,
        String ipAddress,
        String osName,
        String architecture,
        String agentVersion,
        AgentStatus status,
        LocalDateTime lastHeartbeatAt,
        Long heartbeatDelaySeconds,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    private static final long HEARTBEAT_TIMEOUT_SECONDS = 60;

    public static AgentConsoleResponse from(Agent agent) {
        return from(agent, LocalDateTime.now());
    }

    public static AgentConsoleResponse from(Agent agent, LocalDateTime now) {
        Long delaySeconds = heartbeatDelaySeconds(agent.getLastHeartbeatAt(), now);
        AgentStatus observedStatus = agent.getStatus();
        // A read must not overwrite a concurrent heartbeat or an explicit DISABLED state.
        if (observedStatus == AgentStatus.ONLINE
                && (delaySeconds == null || delaySeconds >= HEARTBEAT_TIMEOUT_SECONDS)) {
            observedStatus = AgentStatus.OFFLINE;
        }
        return new AgentConsoleResponse(
                agent.getId(),
                agent.getAgentName(),
                agent.getHostname(),
                agent.getIpAddress(),
                agent.getOsName(),
                agent.getArchitecture(),
                agent.getAgentVersion(),
                observedStatus,
                agent.getLastHeartbeatAt(),
                delaySeconds,
                agent.getCreatedAt(),
                agent.getUpdatedAt()
        );
    }

    private static Long heartbeatDelaySeconds(LocalDateTime lastHeartbeatAt, LocalDateTime now) {
        if (lastHeartbeatAt == null) {
            return null;
        }

        return Math.max(0L, ChronoUnit.SECONDS.between(lastHeartbeatAt, now));
    }
}
