package com.dbfleetops.topology.adapter;
import com.dbfleetops.topology.application.TopologyService;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import java.time.Instant;
import java.util.*;
@RestController
public class TopologyController {
    private final TopologyService service;
    public TopologyController(TopologyService service) {
        this.service=service;
    }
    public record HostRequest(String agentToken, String daemonIdentity) {
    }
    public record TokenRequest(String agentToken) {
    }
    public record ObservationRequest(String agentToken, Long databaseId, String targetVersion, String serverUuid, String status, Instant observedAt) {
    }
    @PostMapping("/internal/v1/agents/{agentId}/topology/host")
    public Map<String, String> bind(@PathVariable Long agentId, @RequestBody HostRequest r) {
        return Map.of("hostId", service.bindHost(agentId, r.agentToken(), r.daemonIdentity()));
    }
    @PostMapping("/internal/v1/agents/{agentId}/topology/targets")
    public List<TopologyService.Target> targets(@PathVariable Long agentId, @RequestBody TokenRequest r) {
        return service.targets(agentId, r.agentToken());
    }
    @PostMapping("/internal/v1/agents/{agentId}/topology/observations")
    public ResponseEntity<Void> observe(@PathVariable Long agentId, @RequestBody ObservationRequest r) {
        service.observe(agentId, r.agentToken(), r.databaseId(), r.targetVersion(), r.serverUuid(), r.status(), r.observedAt());
        return ResponseEntity.noContent().build();
    }
    @GetMapping("/api/v1/database-instances/{id}/topology")
    public TopologyService.View view(@PathVariable Long id) {
        return service.view(id);
    }
}
