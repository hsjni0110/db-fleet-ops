package com.dbfleetops.backup.api;

import com.dbfleetops.backup.application.BackupArtifactService;
import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/agents/{agentId}/protection")
public class AgentProtectionController {
    private final BackupArtifactService artifacts;

    public AgentProtectionController(BackupArtifactService artifacts) {
        this.artifacts = artifacts;
    }

    public record Token(String agentToken) {}

    public record Report(String agentToken, Long artifactId, JsonNode collection) {}

    @PostMapping("/targets")
    public Object targets(@PathVariable Long agentId, @RequestBody Token input) {
        return artifacts.targets(agentId, input.agentToken());
    }

    @PostMapping("/reports")
    public void report(@PathVariable Long agentId, @RequestBody Report input) {
        artifacts.report(agentId, input.agentToken(), input.artifactId(), input.collection());
    }
}
