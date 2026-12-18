package com.dbfleetops.ha.domain;

import java.util.List;

public record FailureAssessment(
        State state,
        String reason,
        List<String> probeIds,
        long topologyVersion,
        boolean automaticRequestAllowed) {
    public enum State {
        UNKNOWN,
        SUSPECT,
        HEALTHY,
        ROUTING_FAILURE,
        CONFIRMED
    }
}
