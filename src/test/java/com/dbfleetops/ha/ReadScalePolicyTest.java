package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.ha.domain.ReadScalePolicy;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class ReadScalePolicyTest {
    static final Instant BASE = Instant.parse("2026-12-30T00:00:00Z");

    static ReadScalePolicy.Sample sample(
            int seconds, double cpu, double read, double selects, double active) {
        return new ReadScalePolicy.Sample(
                BASE.plusSeconds(seconds),
                cpu,
                cpu,
                read,
                selects,
                active,
                20,
                4L * 1024 * 1024 * 1024);
    }

    static ReadScalePolicy.Decision observe(
            ReadScalePolicy policy,
            int seconds,
            double cpu,
            double read,
            double selects,
            double active,
            int ready) {
        return policy.observe(
                sample(seconds, cpu, read, selects, active),
                BASE.plusSeconds(seconds),
                70,
                25,
                10,
                ready,
                1,
                3);
    }

    @Test
    void sustainedReplicaCpuScalesAfterSixtySeconds() {
        var p = new ReadScalePolicy();
        for (int s = 0; s < 60; s += 5)
            assertThat(observe(p, s, 80, 0, 100, 1, 1).action())
                    .isEqualTo(ReadScalePolicy.Action.HOLD);
        assertThat(observe(p, 60, 80, 0, 100, 1, 1).action()).isEqualTo(ReadScalePolicy.Action.OUT);
    }

    @Test
    void replicationCpuWithoutUserReadsDoesNotScale() {
        var p = new ReadScalePolicy();
        for (int s = 0; s <= 120; s += 5)
            assertThat(observe(p, s, 95, 50, 0, 0, 1).action())
                    .isEqualTo(ReadScalePolicy.Action.HOLD);
    }

    @Test
    void readIoCanTriggerButLowCpuCannotShrinkWhileQueriesRun() {
        var p = new ReadScalePolicy();
        for (int s = 0; s <= 60; s += 5) observe(p, s, 10, 20, 100, 1, 1);
        assertThat(observe(p, 65, 10, 20, 100, 1, 1).action())
                .isEqualTo(ReadScalePolicy.Action.OUT);
        p = new ReadScalePolicy();
        for (int s = 0; s <= 650; s += 5)
            assertThat(observe(p, s, 5, 0, 2, 1, 2).action())
                    .isEqualTo(ReadScalePolicy.Action.HOLD);
    }

    @Test
    void staleGapAndDuplicateCannotCompleteWindow() {
        var p = new ReadScalePolicy();
        for (int s = 0; s <= 50; s += 5) observe(p, s, 80, 0, 100, 1, 1);
        assertThat(observe(p, 50, 80, 0, 100, 1, 1).action())
                .isEqualTo(ReadScalePolicy.Action.HOLD);
        assertThat(observe(p, 80, 80, 0, 100, 1, 1).action())
                .isEqualTo(ReadScalePolicy.Action.HOLD);
        assertThat(
                        p.observe(
                                        sample(80, 80, 0, 100, 1),
                                        BASE.plusSeconds(100),
                                        70,
                                        25,
                                        0,
                                        1,
                                        1,
                                        3)
                                .reason())
                .contains("만료");
    }

    @Test
    void scaleInNeedsTenMinutesAndCooldownPreventsReversal() {
        var p = new ReadScalePolicy();
        for (int s = 0; s < 600; s += 5)
            assertThat(observe(p, s, 5, 0, 0, 0, 2).action())
                    .isEqualTo(ReadScalePolicy.Action.HOLD);
        assertThat(observe(p, 600, 5, 0, 0, 0, 2).action()).isEqualTo(ReadScalePolicy.Action.IN);
        p.actionCompleted(BASE.plusSeconds(600));
        for (int s = 605; s < 900; s += 5)
            assertThat(observe(p, s, 90, 0, 100, 1, 1).action())
                    .isEqualTo(ReadScalePolicy.Action.HOLD);
    }

    @Test
    void invalidThresholdsAreRejected() {
        assertThatThrownBy(() -> ReadScalePolicy.validateThresholds(20, 25, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReadScalePolicy.validateThresholds(Double.NaN, 25, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void disabledDiskThresholdIgnoresIoAndMissingDiskSamplesDuringScaleIn() {
        for (Double read : new Double[] {0.003, 100.0, null}) {
            var policy = new ReadScalePolicy();
            ReadScalePolicy.Decision decision = null;
            for (int seconds = 0; seconds <= 600; seconds += 5) {
                var sample =
                        new ReadScalePolicy.Sample(
                                BASE.plusSeconds(seconds), 1, 1, read, 0, 0, 20, 4e9);
                decision = policy.observe(sample, sample.end(), 20, 10, 0, 2, 1, 3);
                if (seconds < 600)
                    assertThat(decision.action()).isEqualTo(ReadScalePolicy.Action.HOLD);
            }
            assertThat(decision.action()).isEqualTo(ReadScalePolicy.Action.IN);
        }
    }

    @Test
    void scaleInIgnoresDiskThresholdAndDoesNotWaitForExtraCooldown() {
        var policy = new ReadScalePolicy();
        policy.actionCompleted(BASE);
        for (int seconds = 0; seconds <= 600; seconds += 5) {
            var sample =
                    new ReadScalePolicy.Sample(
                            BASE.plusSeconds(seconds), 1, 1, null, 0, 0, 20, 4e9);
            assertThat(policy.observe(sample, sample.end(), 20, 10, 10, 2, 1, 3).action())
                    .isEqualTo(
                            seconds < 600
                                    ? ReadScalePolicy.Action.HOLD
                                    : ReadScalePolicy.Action.IN);
        }
    }
}
