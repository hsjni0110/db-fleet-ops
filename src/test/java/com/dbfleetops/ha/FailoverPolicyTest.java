package com.dbfleetops.ha;

import static com.dbfleetops.ha.domain.ObservationWindow.Path.*;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.domain.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class FailoverPolicyTest {
    private final Instant start = Instant.parse("2026-12-18T00:00:00Z");
    private final HAPolicy policy = HAPolicy.defaults(true);
    private final FailoverPolicy evaluator = new FailoverPolicy();

    @Test
    void sqlTimeoutAndMissingReportHaveDifferentMeaning() {
        var timeout = window();
        for (int i = 0; i < 3; i++) round(timeout, i, false, false, true);
        assertThat(evaluate(timeout, 5).state()).isEqualTo(FailureAssessment.State.CONFIRMED);
        assertThat(evaluate(window(), 5).state()).isEqualTo(FailureAssessment.State.UNKNOWN);
    }

    @Test
    void transientFailureDoesNotCreateFailover() {
        var window = window();
        round(window, 0, false, false, true);
        assertThat(evaluate(window, 1).automaticRequestAllowed()).isFalse();
        round(window, 1, true, true, true);
        round(window, 2, true, true, true);
        assertThat(evaluate(window, 5).state()).isEqualTo(FailureAssessment.State.HEALTHY);
    }

    @Test
    void proxyFailureDoesNotPromoteDatabase() {
        var window = window();
        for (int i = 0; i < 3; i++) round(window, i, false, true, true);
        var assessment = evaluate(window, 5);
        assertThat(assessment.state()).isEqualTo(FailureAssessment.State.ROUTING_FAILURE);
        assertThat(assessment.automaticRequestAllowed()).isFalse();
    }

    @Test
    void disabledPolicyNeverStartsAutomaticTransition() {
        var window = window();
        for (int i = 0; i < 3; i++) round(window, i, false, false, true);
        var result = evaluator.evaluate(window, HAPolicy.defaults(false), start.plusSeconds(5));
        assertThat(result.state()).isEqualTo(FailureAssessment.State.CONFIRMED);
        assertThat(result.automaticRequestAllowed()).isFalse();
    }

    @Test
    void missingOrLateObservationCannotTriggerFailover() {
        var window = window();
        round(window, 0, false, false, true);
        round(window, 1, false, false, true);
        var requested = start.plusSeconds(4);
        for (var path : ObservationWindow.Path.values()) {
            var probe = window.issue(path, requested, requested.plusSeconds(2));
            assertThat(
                            window.report(
                                    probe.id(),
                                    "primary",
                                    "uuid",
                                    1,
                                    false,
                                    requested.plusSeconds(3)))
                    .isFalse();
        }
        assertThat(evaluate(window, 7).state()).isEqualTo(FailureAssessment.State.UNKNOWN);
        assertThat(evaluate(window, 20).automaticRequestAllowed()).isFalse();
    }

    @Test
    void duplicatesAndOutOfOrderReportsDoNotCountAsNewFailures() {
        var window = window();
        round(window, 0, false, false, true);
        for (var path : ObservationWindow.Path.values()) {
            var older = window.issue(path, start.plusSeconds(2), start.plusSeconds(5));
            var newer = window.issue(path, start.plusSeconds(3), start.plusSeconds(5));
            assertThat(window.report(newer.id(), "primary", "uuid", 1, false, start.plusSeconds(4)))
                    .isTrue();
            assertThat(window.report(newer.id(), "primary", "uuid", 1, false, start.plusSeconds(4)))
                    .isFalse();
            assertThat(window.report(older.id(), "primary", "uuid", 1, false, start.plusSeconds(4)))
                    .isFalse();
        }
        assertThat(evaluate(window, 4).automaticRequestAllowed()).isFalse();
    }

    @Test
    void foreignIdentityAndRestartCannotReuseFailures() {
        var window = window();
        for (int i = 0; i < 3; i++) round(window, i, false, false, true);
        assertThat(evaluate(window, 5).automaticRequestAllowed()).isTrue();
        assertThat(evaluate(window(), 5).automaticRequestAllowed()).isFalse();
        var probe = window.issue(SERVICE, start.plusSeconds(6), start.plusSeconds(8));
        assertThat(
                        window.report(
                                probe.id(),
                                "primary",
                                "other-uuid",
                                1,
                                false,
                                start.plusSeconds(7)))
                .isFalse();
        assertThat(evaluate(window, 9).automaticRequestAllowed()).isFalse();
    }

    @Test
    void missingRoundBreaksConsecutiveFailures() {
        var window = window();
        round(window, 0, false, false, true);
        round(window, 1, false, false, true);
        for (var path : ObservationWindow.Path.values()) {
            window.issue(path, start.plusSeconds(4), start.plusSeconds(6));
        }
        round(window, 3, false, false, true);
        assertThat(evaluate(window, 7).state()).isEqualTo(FailureAssessment.State.SUSPECT);
    }

    @Test
    void invalidPolicyCannotAuthorizeSingleSampleOrUnboundedWaiting() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                new HAPolicy(
                                        true,
                                        java.time.Duration.ofSeconds(2),
                                        java.time.Duration.ZERO,
                                        java.time.Duration.ofSeconds(6),
                                        3,
                                        2,
                                        1))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                new HAPolicy(
                                        true,
                                        java.time.Duration.ofSeconds(2),
                                        java.time.Duration.ofSeconds(1),
                                        java.time.Duration.ofSeconds(6),
                                        0,
                                        2,
                                        1))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                new HAPolicy(
                                        true,
                                        java.time.Duration.ofSeconds(2),
                                        java.time.Duration.ofSeconds(1),
                                        java.time.Duration.ofSeconds(6),
                                        65,
                                        2,
                                        1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ObservationWindow window() {
        return new ObservationWindow("primary", "uuid", 1);
    }

    private FailureAssessment evaluate(ObservationWindow window, int seconds) {
        return evaluator.evaluate(window, policy, start.plusSeconds(seconds));
    }

    private void round(
            ObservationWindow window,
            int index,
            boolean service,
            boolean direct,
            boolean management) {
        var at = start.plusSeconds(index * 2L);
        for (var path : ObservationWindow.Path.values()) {
            var probe = window.issue(path, at, at.plusSeconds(2));
            boolean healthy =
                    switch (path) {
                        case SERVICE -> service;
                        case DIRECT -> direct;
                        case MANAGEMENT -> management;
                    };
            assertThat(window.report(probe.id(), "primary", "uuid", 1, healthy, at.plusSeconds(1)))
                    .isTrue();
        }
    }
}
