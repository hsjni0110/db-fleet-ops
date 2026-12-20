package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.HAObservationService;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/internal/v1/agents/{agentId}/ha")
public class HAAgentController {
    private final HAObservationService observations;
    private final com.dbfleetops.ha.application.TransitionService transitions;

    public HAAgentController(
            HAObservationService observations,
            com.dbfleetops.ha.application.TransitionService transitions) {
        this.observations = observations;
        this.transitions = transitions;
    }

    public record Token(String agentToken) {}

    public record Report(String agentToken, HAObservationService.ManagementReport observation) {}

    public record Authorization(String agentToken, Long taskId, int executionAttempt) {}

    @PostMapping("/authorize")
    public void authorize(@PathVariable Long agentId, @RequestBody Authorization request) {
        transitions.authorize(
                agentId, request.agentToken(), request.taskId(), request.executionAttempt());
    }

    @PostMapping("/targets")
    public List<HAObservationService.ManagementTarget> targets(
            @PathVariable Long agentId, @RequestBody Token request) {
        return observations.managementTargets(agentId, request.agentToken());
    }

    @PostMapping("/observations")
    public void report(@PathVariable Long agentId, @RequestBody Report request) {
        observations.managementReport(agentId, request.agentToken(), request.observation());
    }
}
