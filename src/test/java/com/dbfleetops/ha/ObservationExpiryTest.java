package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.domain.ObservationWindow;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

class ObservationExpiryTest {
    private final Instant start = Instant.parse("2026-01-01T00:00:00Z");
    private final Duration freshness = Duration.ofSeconds(6);
    private final ObjectMapper json =
            new ObjectMapper()
                    .findAndRegisterModules()
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void exposesReceivedTimeAndActualRequestedBasedExpiry() {
        var window = observed();
        var view =
                json.valueToTree(
                        window.state(
                                ObservationWindow.Path.DIRECT, start.plusSeconds(2), freshness));
        assertThat(view.path("observedAt").asText()).isEqualTo("2026-01-01T00:00:01Z");
        assertThat(view.path("validUntil").asText()).isEqualTo("2026-01-01T00:00:06Z");
        assertThat(
                        window.state(ObservationWindow.Path.DIRECT, start.plusSeconds(6), freshness)
                                .known())
                .isFalse();
    }

    @Test
    void pendingReportDeadlineCanExpireAnOtherwiseFreshObservation() {
        var window = observed();
        window.issue(ObservationWindow.Path.DIRECT, start.plusSeconds(2), start.plusSeconds(4));
        var view =
                json.valueToTree(
                        window.state(
                                ObservationWindow.Path.DIRECT, start.plusSeconds(3), freshness));
        assertThat(view.path("validUntil").asText()).isEqualTo("2026-01-01T00:00:04Z");
        var expired =
                json.valueToTree(
                        window.state(
                                ObservationWindow.Path.DIRECT, start.plusSeconds(4), freshness));
        assertThat(expired.path("known").asBoolean()).isFalse();
        assertThat(expired.path("observedAt").isNull()).isTrue();
        assertThat(expired.path("validUntil").isNull()).isTrue();
    }

    private ObservationWindow observed() {
        var window = new ObservationWindow("primary", "uuid", 1);
        var probe = window.issue(ObservationWindow.Path.DIRECT, start, start.plusSeconds(2));
        assertThat(window.report(probe.id(), "primary", "uuid", 1, true, start.plusSeconds(1)))
                .isTrue();
        return window;
    }
}
