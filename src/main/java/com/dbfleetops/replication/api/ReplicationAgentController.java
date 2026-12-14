package com.dbfleetops.replication.api;

import com.dbfleetops.replication.application.ReplicationObservationService;
import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/internal/v1/agents/{agentId}/replication")
public class ReplicationAgentController {
    private final ReplicationObservationService observations;

    public ReplicationAgentController(ReplicationObservationService observations) {
        this.observations = observations;
    }

    public record Token(String agentToken) {}

    public record Report(
            String agentToken, String instanceId, long topologyVersion, JsonNode observation) {}

    @PostMapping("/targets")
    public List<ReplicationObservationService.Target> targets(
            @PathVariable Long agentId, @RequestBody Token request) {
        return observations.targets(agentId, request.agentToken());
    }

    @PostMapping("/observations")
    public ReplicationObservationService.Routing observe(
            @PathVariable Long agentId, @RequestBody Report request) {
        return observations.observe(
                agentId,
                request.agentToken(),
                request.instanceId(),
                request.topologyVersion(),
                request.observation());
    }

    public record RoutingReport(
            String agentToken,
            String instanceId,
            long topologyVersion,
            boolean applied,
            String mode,
            java.time.Instant observedAt) {}

    @PostMapping("/routing")
    public void routing(@PathVariable Long agentId, @RequestBody RoutingReport request) {
        observations.routing(
                agentId,
                request.agentToken(),
                request.instanceId(),
                request.topologyVersion(),
                request.applied(),
                request.mode(),
                request.observedAt());
    }
}
