package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.domain.ReadScalePolicy;
import com.dbfleetops.ha.domain.ReadScalingState;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class ReadScalingStateTest {
    private static final Instant BASE = Instant.parse("2026-12-21T00:00:00Z");

    private ReadScalingState expanded() {
        var state = new ReadScalingState("cluster");
        state.configure(true, "app", "encrypted", 100, 50, 60, 600, 300);
        state.started(
                1L,
                "replica",
                ReadScalePolicy.Action.OUT,
                new ReadScalePolicy.Sample(BASE, BASE.plusSeconds(10), 1900, 1900, 0, 80.0, 0L));
        state.finished(true, BASE.plusSeconds(20));
        return state;
    }

    @Test
    void unchangedPerformancePausesFurtherExpansion() {
        var state = expanded();
        state.checkEffect(
                new ReadScalePolicy.Sample(
                        BASE.plusSeconds(320), BASE.plusSeconds(330), 1900, 1900, 0, 80.0, 0L));
        assertThat(state.isExpansionPaused()).isTrue();
        assertThat(state.needsEffectCheck()).isFalse();
    }

    @Test
    void errorResponsesCannotCountAsImprovedThroughput() {
        var state = expanded();
        state.checkEffect(
                new ReadScalePolicy.Sample(
                        BASE.plusSeconds(320), BASE.plusSeconds(330), 2000, 2100, 1500, 10.0, 0L));
        assertThat(state.needsEffectCheck()).isTrue();
    }

    @Test
    void zeroCompletedReadsCannotBeAnImprovementOverZero() {
        var state = new ReadScalingState("cluster");
        state.configure(true, "app", "encrypted", 100, 50, 60, 600, 300);
        state.started(
                1L,
                "replica",
                ReadScalePolicy.Action.OUT,
                new ReadScalePolicy.Sample(BASE, BASE.plusSeconds(10), 1900, 0, 0, null, 1900L));
        state.finished(true, BASE.plusSeconds(20));
        state.checkEffect(
                new ReadScalePolicy.Sample(
                        BASE.plusSeconds(320), BASE.plusSeconds(330), 1900, 0, 0, null, 1900L));
        assertThat(state.isExpansionPaused()).isTrue();
    }

    @Test
    void failureRequiresOperatorAndDoesNotScheduleBlindRetry() {
        var state = expanded();
        state.started(
                2L,
                "replica",
                ReadScalePolicy.Action.IN,
                new ReadScalePolicy.Sample(BASE, BASE.plusSeconds(10), 10, 10, 0, 5.0, 0L));
        state.finished(false, BASE.plusSeconds(400));
        assertThat(state.isEnabled()).isFalse();
        assertThat(state.getPendingJobId()).isNull();
    }
}
