package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.replication.domain.ReplicaDeployment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.UUID;

class ReplicaObservationExpiryTest {
    private final Instant start = Instant.parse("2026-01-01T00:00:00Z");

    @ParameterizedTest
    @CsvSource({"0,5", "5,0"})
    void expiresAtTheEarlierReplicationOrRoutingDeadline(
            int observationSeconds, int routingSeconds) {
        var replica = replica();
        replica.observe(true, null, "{}", start.plusSeconds(observationSeconds));
        replica.routing(true, "ready", start.plusSeconds(routingSeconds));
        assertThat(replica.eligibilityValidUntil()).isEqualTo(start.plusSeconds(15));
        assertThat(replica.isEligibleAt(start.plusSeconds(15).minusNanos(1))).isTrue();
        assertThat(replica.isEligibleAt(start.plusSeconds(15))).isFalse();
    }

    @Test
    void incompleteObservationPairHasNoKnownEligibilityDeadline() {
        var replica = replica();
        assertThat(replica.eligibilityValidUntil()).isNull();
        replica.observe(true, null, "{}", start);
        assertThat(replica.eligibilityValidUntil()).isNull();
        var routingOnly = replica();
        routingOnly.routing(true, "ready", start);
        assertThat(routingOnly.eligibilityValidUntil()).isNull();
    }

    private ReplicaDeployment replica() {
        return new ReplicaDeployment(UUID.randomUUID().toString(), "cluster", "host", "source", 1L);
    }
}
