package com.dbfleetops.health.investigation;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record DiagnosticEvidence(String question, String status, String message, Instant observedAt,
                                 String sql, List<Object> parameters, List<Map<String, Object>> rows) {
    static DiagnosticEvidence unavailable(String question, String status, String message) {
        return new DiagnosticEvidence(question, status, message, Instant.now(), "", List.of(), List.of());
    }
}
