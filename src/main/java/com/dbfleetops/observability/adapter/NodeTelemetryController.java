package com.dbfleetops.observability.adapter;

import com.dbfleetops.observability.application.NodeTelemetryService;
import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Agent 전용 관측 보고와 콘솔의 읽기 전용 부하 조회 API다. */
@RestController
public class NodeTelemetryController {
    private final NodeTelemetryService service;

    public NodeTelemetryController(NodeTelemetryService service) {
        this.service = service;
    }

    public record Token(String agentToken) {}

    public record Report(String agentToken, JsonNode observation) {}

    @PostMapping("/internal/v1/agents/{agentId}/telemetry/targets")
    public List<NodeTelemetryService.Target> targets(
            @PathVariable Long agentId, @RequestBody Token request) {
        return service.targets(agentId, request.agentToken());
    }

    @PostMapping("/internal/v1/agents/{agentId}/telemetry/observations")
    public void report(@PathVariable Long agentId, @RequestBody Report request) {
        service.report(agentId, request.agentToken(), request.observation());
    }

    @GetMapping("/api/clusters/{clusterId}/telemetry")
    public NodeTelemetryService.View view(@PathVariable String clusterId) {
        return service.view(clusterId);
    }
}
