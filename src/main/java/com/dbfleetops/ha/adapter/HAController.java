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
            Integer recoveryThreshold,
            FailoverStrategy strategy,
            Boolean dataLossAccepted,
            Long expectedPolicyVersion) {
        public Configure(
                boolean enabled,
                Long intervalMillis,
                Long sqlTimeoutMillis,
                Long freshnessMillis,
                Integer failureThreshold,
                Integer recoveryThreshold) {
            this(
                    enabled,
                    intervalMillis,
                    sqlTimeoutMillis,
                    freshnessMillis,
                    failureThreshold,
                    recoveryThreshold,
                    null,
                    null,
                    null);
        }

        public HAPolicy apply(HAPolicy current) {
            var updated =
                    new HAPolicy(
                            enabled,
                            java.time.Duration.ofMillis(
                                    intervalMillis == null
                                            ? current.getIntervalMillis()
                                            : intervalMillis),
                            java.time.Duration.ofMillis(
                                    sqlTimeoutMillis == null
                                            ? current.getSqlTimeoutMillis()
                                            : sqlTimeoutMillis),
                            java.time.Duration.ofMillis(
                                    freshnessMillis == null
                                            ? current.getFreshnessMillis()
                                            : freshnessMillis),
                            failureThreshold == null
                                    ? current.failureThreshold()
                                    : failureThreshold,
                            recoveryThreshold == null
                                    ? current.recoveryThreshold()
                                    : recoveryThreshold,
                            current.version(),
                            strategy == null ? current.strategy() : strategy,
                            dataLossAccepted == null
                                    ? current.dataLossAccepted()
                                    : dataLossAccepted);
            if (updated.getIntervalMillis() < 1000 || updated.getSqlTimeoutMillis() > 10000)
                throw new IllegalArgumentException("관측 주기는 1초 이상, SQL 제한 시간은 10초 이하여야 합니다.");
            return updated;
        }
    }

    public record Status(
            HAPolicy policy,
            List<FailureIncident> incidents,
            FailureAssessment assessment,
            java.util.Map<?, ?> paths,
            List<TransitionRun> transitions,
            com.dbfleetops.ha.application.TransitionService.Statistics statistics,
            String clusterId,
            String primaryInstanceId,
            long topologyVersion,
            java.time.Instant sampledAt) {}

    @PutMapping("/ha-policy")
    public HAPolicy configure(@PathVariable String clusterId, @RequestBody Configure request) {
        try {
            return coordinator.configure(
                    clusterId, request.expectedPolicyVersion(), request::apply);
        } catch (IllegalArgumentException invalid) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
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
                transitions.statistics(clusterId),
                snapshot.clusterId(),
                snapshot.primaryInstanceId(),
                snapshot.topologyVersion(),
                snapshot.sampledAt());
    }
}
