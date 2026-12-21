package com.dbfleetops.ha;

import static com.dbfleetops.ha.domain.ReadScalePolicy.Action.*;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.ha.domain.ReadScalePolicy;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class ReadScalePolicyTest {
    private static final Instant BASE = Instant.parse("2026-12-21T00:00:00Z");
    private final ReadScalePolicy policy = new ReadScalePolicy();

    private ReadScalePolicy.Decision report(int second, long reads, double latency, int ready) {
        var sample =
                new ReadScalePolicy.Sample(
                        BASE.plusSeconds(second - 10),
                        BASE.plusSeconds(second),
                        reads,
                        reads,
                        0,
                        reads == 0 ? null : latency,
                        0L);
        return policy.observe(sample, BASE.plusSeconds(second), 100, 50, ready, 2, 4);
    }

    @Test
    void sustainedReadDemandScalesOnlyAfterFullWindow() {
        for (int time = 10; time < 60; time += 10) {
            assertThat(report(time, 1900, 80, 2).action()).isEqualTo(HOLD);
        }
        assertThat(report(60, 1900, 80, 2).action()).isEqualTo(OUT);
    }

    @Test
    void lowDemandRequiresTenMinutesAndCannotCrossMinimum() {
        for (int time = 10; time < 600; time += 10) {
            assertThat(report(time, 500, 20, 3).action()).isEqualTo(HOLD);
        }
        assertThat(report(600, 500, 20, 3).action()).isEqualTo(IN);
        policy.reset();
        for (int time = 10; time <= 610; time += 10) {
            assertThat(report(time, 500, 20, 2).action()).isEqualTo(HOLD);
        }
    }

    @Test
    void writeOnlyLoadDoesNotScaleReads() {
        for (int time = 10; time <= 120; time += 10) {
            assertThat(report(time, 0, 0, 2).action()).isEqualTo(HOLD);
        }
    }

    @Test
    void missingIntervalsAndReplayedSamplesCannotAccumulateWindow() {
        for (int time = 10; time <= 50; time += 10) report(time, 1900, 80, 2);
        assertThat(report(80, 1900, 80, 2).action()).isEqualTo(HOLD);
        for (int repeat = 0; repeat < 10; repeat++) {
            assertThat(report(80, 1900, 80, 2).action()).isEqualTo(HOLD);
        }
    }

    @Test
    void successfulActionStartsFiveMinuteCooldownAndMaximumIsRespected() {
        policy.actionCompleted(BASE);
        for (int time = 10; time < 300; time += 10) {
            assertThat(report(time, 1900, 80, 2).action()).isEqualTo(HOLD);
        }
        policy.reset();
        for (int time = 310; time < 400; time += 10) {
            assertThat(report(time, 4000, 80, 4).action()).isEqualTo(HOLD);
        }
    }

    @Test
    void unfinishedReadsPreventScaleInEvenWhenNoNewRequestsArrive() {
        for (int second = 10; second <= 610; second += 10) {
            var sample =
                    new ReadScalePolicy.Sample(
                            BASE.plusSeconds(second - 10),
                            BASE.plusSeconds(second),
                            0,
                            0,
                            0,
                            null,
                            1L);
            assertThat(policy.observe(sample, BASE.plusSeconds(second), 100, 50, 3, 2, 4).action())
                    .isEqualTo(HOLD);
        }
    }

    @Test
    void invalidOrStaleMetricsDoNotAuthorizeChanges() {
        assertThatThrownBy(
                        () ->
                                policy.observe(
                                        new ReadScalePolicy.Sample(
                                                BASE, BASE.plusSeconds(10), -1, 0, 0, null, 0L),
                                        BASE.plusSeconds(10),
                                        100,
                                        50,
                                        2,
                                        2,
                                        4))
                .isInstanceOf(IllegalArgumentException.class);
        var stale = new ReadScalePolicy.Sample(BASE, BASE.plusSeconds(10), 1900, 1900, 0, 80.0, 0L);
        assertThat(policy.observe(stale, BASE.plusSeconds(50), 100, 50, 2, 2, 4).action())
                .isEqualTo(HOLD);
    }
}
