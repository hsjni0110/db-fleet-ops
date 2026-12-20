package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.domain.TransitionGate;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class TransitionGateTest {
    private final TransitionGate gate = new TransitionGate();
    private final Instant now = Instant.parse("2026-12-18T00:00:00Z");
    private final TransitionGate.Source source = new TransitionGate.Source(true, true);
    private final TransitionGate.Candidate replica =
            new TransitionGate.Candidate("candidate", true, true, true);

    @Test
    void finalGtidAndFenceAreBothRequiredForHA() {
        assertThat(gate.rejection(TransitionGate.Intent.HA_FAILOVER, source, replica, null, now))
                .isNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.HA_FAILOVER,
                                new TransitionGate.Source(false, true),
                                replica,
                                null,
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.HA_FAILOVER,
                                new TransitionGate.Source(true, false),
                                replica,
                                null,
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.HA_FAILOVER,
                                source,
                                new TransitionGate.Candidate("candidate", true, false, true),
                                null,
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.HA_FAILOVER,
                                source,
                                new TransitionGate.Candidate("candidate", false, true, true),
                                null,
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.HA_FAILOVER,
                                source,
                                new TransitionGate.Candidate("candidate", true, true, false),
                                null,
                                now))
                .isNotNull();
    }

    @Test
    void pitrUsesApprovedPointInsteadOfLatestSourceGtid() {
        var restored = new TransitionGate.Candidate("candidate", false, false, false);
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                new TransitionGate.Source(true, false),
                                restored,
                                approval("candidate", "v1", true, now.plusSeconds(60)),
                                now))
                .isNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                new TransitionGate.Source(false, false),
                                restored,
                                approval("candidate", "v1", true, now.plusSeconds(60)),
                                now))
                .isNotNull();
    }

    @Test
    void pitrRequiresExplicitCurrentApprovalAndFullServiceScope() {
        assertThat(gate.rejection(TransitionGate.Intent.PITR_CUTOVER, source, replica, null, now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                source,
                                replica,
                                approval("candidate", "v1", true, now),
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                source,
                                replica,
                                approval("candidate", "v1", false, now.plusSeconds(60)),
                                now))
                .isNotNull();
    }

    @Test
    void pitrApprovalCannotSurviveTargetMutation() {
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                source,
                                replica,
                                approval("candidate", "v2", true, now.plusSeconds(60)),
                                now))
                .isNotNull();
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER,
                                source,
                                replica,
                                approval("different", "v1", true, now.plusSeconds(60)),
                                now))
                .isNotNull();
    }

    @Test
    void emptyApprovalCannotPassByMatchingEmptyBindings() {
        var empty = new TransitionGate.Binding(null, "candidate", "", "", "", 0, "", "");
        var approval =
                new TransitionGate.Approval(empty, empty, now.plusSeconds(60), true, true, true);
        assertThat(
                        gate.rejection(
                                TransitionGate.Intent.PITR_CUTOVER, source, replica, approval, now))
                .isNotNull();
    }

    private TransitionGate.Approval approval(
            String target, String currentVersion, boolean fullScope, Instant expires) {
        var approved =
                new TransitionGate.Binding(
                        7L, target, "v1", "checks-1", "rules-1", 3, "orders", "after-13:59");
        var current =
                new TransitionGate.Binding(
                        7L,
                        target,
                        currentVersion,
                        "checks-1",
                        "rules-1",
                        3,
                        "orders",
                        "after-13:59");
        return new TransitionGate.Approval(approved, current, expires, fullScope, true, true);
    }
}
