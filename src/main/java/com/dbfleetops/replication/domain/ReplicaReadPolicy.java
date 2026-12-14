package com.dbfleetops.replication.domain;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 관측이 빠졌거나 해석할 수 없을 때도 읽기 편입을 거부한다. */
public class ReplicaReadPolicy {
    private static final Duration FRESHNESS = Duration.ofSeconds(15);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(2);

    public String rejection(
            JsonNode observation, String sourceUuid, String replicaUuid, Instant now) {
        if (!sourceUuid.equals(observation.path("sourceUuid").asText())
                || !replicaUuid.equals(observation.path("serverUuid").asText())) {
            return "복제 출처 또는 Replica UUID 불일치";
        }
        try {
            Instant at = Instant.parse(observation.path("observedAt").asText());
            if (at.isBefore(now.minus(FRESHNESS)) || at.isAfter(now.plus(CLOCK_SKEW))) {
                return "복제 관측 만료";
            }
        } catch (Exception invalid) {
            return "복제 관측 시각 없음";
        }
        for (String field :
                List.of(
                        "receiverRunning",
                        "applierRunning",
                        "readOnly",
                        "superReadOnly",
                        "autoPosition")) {
            if (!observation.path(field).isBoolean() || !observation.path(field).booleanValue()) {
                return "복제 실행·읽기 전용 조건 미충족: " + field;
            }
        }
        for (String field : List.of("missingGtid", "errantGtid", "error")) {
            if (!observation.path(field).isTextual()
                    || !observation.path(field).asText().isEmpty()) {
                return "GTID 또는 관측 오류: " + field;
            }
        }
        if (observation.path("executedGtid").asText().isBlank()
                || !observation.path("filtered").isBoolean()
                || observation.path("filtered").asBoolean()) {
            return "GTID 근거 누락 또는 복제 필터 감지";
        }
        for (String field : List.of("receiverError", "applierError", "lagSeconds")) {
            if (!observation.path(field).isIntegralNumber()
                    || observation.path(field).asLong() != 0) {
                return "복제 오류 또는 동기화 미완료: " + field;
            }
        }
        return null;
    }
}
