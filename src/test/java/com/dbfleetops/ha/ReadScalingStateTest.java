package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.ha.domain.*;

import org.junit.jupiter.api.Test;

class ReadScalingStateTest {
    private ReadScalingState expanded() {
        var s = new ReadScalingState("cluster");
        s.configure(true, 70, 25, 0, 60, 600, 300);
        s.started(
                1L,
                "replica",
                ReadScalePolicy.Action.OUT,
                ReadScalePolicyTest.sample(0, 80, 0, 100, 1));
        s.finished(true, ReadScalePolicyTest.BASE);
        return s;
    }

    @Test
    void legacyPolicyRequiresExplicitResourceConfiguration() {
        assertThat(new ReadScalingState("c").usesAgentResources()).isFalse();
    }

    @Test
    void noImprovementPausesFurtherExpansion() {
        var s = expanded();
        s.checkEffect(ReadScalePolicyTest.sample(310, 80, 0, 100, 1));
        assertThat(s.isExpansionPaused()).isTrue();
    }

    @Test
    void improvementAtComparableDemandAllowsNextExpansion() {
        var s = expanded();
        s.checkEffect(ReadScalePolicyTest.sample(310, 40, 0, 100, 1));
        assertThat(s.isExpansionPaused()).isFalse();
        assertThat(s.needsEffectCheck()).isFalse();
    }

    @Test
    void changedDemandDoesNotClaimImprovement() {
        var s = expanded();
        s.decision("축소 조건 유지 10초 / 600초");
        s.checkEffect(ReadScalePolicyTest.sample(310, 10, 0, 5, 0));
        assertThat(s.getReason()).isEqualTo("축소 조건 유지 10초 / 600초");
        assertThat(s.getExpansionEffectReason()).contains("비교");
        assertThat(s.needsEffectCheck()).isTrue();
    }

    @Test
    void pendingWorkCannotBeResetAndFailureDisablesPolicy() {
        var s = new ReadScalingState("c");
        s.configure(true, 70, 25, 0, 60, 600, 300);
        s.started(
                1L, "r", ReadScalePolicy.Action.OUT, ReadScalePolicyTest.sample(0, 80, 0, 100, 1));
        assertThatThrownBy(() -> s.configure(true, 70, 25, 0, 60, 600, 300))
                .isInstanceOf(IllegalArgumentException.class);
        s.finished(false, ReadScalePolicyTest.BASE);
        assertThat(s.isEnabled()).isFalse();
        assertThat(s.getPendingJobId()).isNull();
    }

    @Test
    void diskTriggeredExpansionUsesDiskImprovement() {
        var state = new ReadScalingState("io");
        state.configure(true, 70, 25, 10, 60, 600, 300);
        state.started(
                1L,
                "replica",
                ReadScalePolicy.Action.OUT,
                ReadScalePolicyTest.sample(0, 10, 20, 100, 1));
        state.finished(true, ReadScalePolicyTest.BASE);
        state.checkEffect(ReadScalePolicyTest.sample(310, 10, 8, 100, 1));
        assertThat(state.isExpansionPaused()).isFalse();
        assertThat(state.needsEffectCheck()).isFalse();
    }
}
