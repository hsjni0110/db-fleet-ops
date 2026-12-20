package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.FailoverCoordinator;
import com.dbfleetops.ha.domain.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/clusters/{clusterId}")
public class HAController {
    private final FailoverCoordinator coordinator;
    private final com.dbfleetops.ha.application.TransitionService transitions;
    private final com.dbfleetops.ha.application.HAObservationService observations;

    public HAController(
            FailoverCoordinator coordinator,
            com.dbfleetops.ha.application.HAObservationService observations,
            com.dbfleetops.ha.application.TransitionService transitions) {
        this.transitions = transitions;
        this.observations = observations;
        this.coordinator = coordinator;
    }

    public record Configure(
            boolean enabled,
            Long intervalMillis,
            Long sqlTimeoutMillis,
            Long freshnessMillis,
            Integer failureThreshold,
            Integer recoveryThreshold) {}

    public record Status(
            HAPolicy policy,
            List<FailureIncident> incidents,
            FailureAssessment assessment,
            java.util.Map<?, ?> paths,
            List<TransitionRun> transitions,
            com.dbfleetops.ha.application.TransitionService.Statistics statistics) {}

    @PutMapping("/ha-policy")
    public HAPolicy configure(@PathVariable String clusterId, @RequestBody Configure request) {
        var current = coordinator.policy(clusterId);
        try {
            var updated =
                    new HAPolicy(
                            request.enabled(),
                            java.time.Duration.ofMillis(
                                    request.intervalMillis() == null
                                            ? current.interval().toMillis()
                                            : request.intervalMillis()),
                            java.time.Duration.ofMillis(
                                    request.sqlTimeoutMillis() == null
                                            ? current.sqlTimeout().toMillis()
                                            : request.sqlTimeoutMillis()),
                            java.time.Duration.ofMillis(
                                    request.freshnessMillis() == null
                                            ? current.freshness().toMillis()
                                            : request.freshnessMillis()),
                            request.failureThreshold() == null
                                    ? current.failureThreshold()
                                    : request.failureThreshold(),
                            request.recoveryThreshold() == null
                                    ? current.recoveryThreshold()
                                    : request.recoveryThreshold(),
                            current.version());
            if (updated.interval().toMillis() < 1000 || updated.sqlTimeout().toMillis() > 10000) {
                throw new IllegalArgumentException("관측 주기는 1초 이상, SQL 제한 시간은 10초 이하여야 합니다.");
            }
            coordinator.configure(clusterId, updated);
        } catch (IllegalArgumentException invalid) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
        return coordinator.policy(clusterId);
    }

    @PostMapping("/switchover")
    @org.springframework.web.bind.annotation.ResponseStatus(
            org.springframework.http.HttpStatus.ACCEPTED)
    public TransitionRun switchover(
            @PathVariable String clusterId,
            @RequestBody
                    com.dbfleetops.ha.application.TransitionService.SwitchoverRequest request) {
        return transitions.requestSwitchover(clusterId, request);
    }

    @GetMapping("/ha")
    public Status status(@PathVariable String clusterId) {
        var policy = coordinator.policy(clusterId);
        var snapshot = observations.snapshot(clusterId, policy);
        return new Status(
                policy,
                coordinator.incidents(clusterId),
                snapshot.assessment(),
                snapshot.paths(),
                transitions.history(clusterId),
                transitions.statistics(clusterId));
    }
}
