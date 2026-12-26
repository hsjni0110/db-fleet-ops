package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.ha.domain.*;

import org.junit.jupiter.api.Test;

class HAStrategyTest {
    @Test
    void defaultsRemainLosslessAndDisabled() {
        assertThat(HAPolicy.defaults(false).strategy()).isEqualTo(FailoverStrategy.LOSSLESS);
        assertThat(HAPolicy.defaults(false).dataLossAccepted()).isFalse();
    }

    @Test
    void bestEffortRequiresExplicitAcceptance() {
        var p = HAPolicy.defaults(false);
        assertThatThrownBy(
                        () ->
                                new HAPolicy(
                                        false,
                                        p.interval(),
                                        p.sqlTimeout(),
                                        p.freshness(),
                                        3,
                                        2,
                                        1,
                                        FailoverStrategy.BEST_EFFORT,
                                        false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void losslessDiscardsConsentAndCannotSeedAnImplicitBestEffortSwitch() {
        var defaults = HAPolicy.defaults(false);
        var lossless =
                new HAPolicy(
                        false,
                        defaults.interval(),
                        defaults.sqlTimeout(),
                        defaults.freshness(),
                        3,
                        2,
                        1,
                        FailoverStrategy.LOSSLESS,
                        true);
        assertThat(lossless.dataLossAccepted()).isFalse();
        var switchWithoutConsent =
                new com.dbfleetops.ha.adapter.HAController.Configure(
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                        FailoverStrategy.BEST_EFFORT,
                        null,
                        1L);
        assertThatThrownBy(() -> switchWithoutConsent.apply(lossless))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void legacyNullStrategiesRemainLosslessWhenHydratedOrSnapshotted() {
        var run =
                new TransitionRun(
                        "run",
                        "cluster",
                        1L,
                        TransitionGate.Intent.HA_FAILOVER,
                        "source",
                        "source-uuid",
                        "target",
                        "target-uuid",
                        1,
                        1);
        org.springframework.test.util.ReflectionTestUtils.setField(run, "strategy", null);
        assertThat(run.getStrategy()).isEqualTo(FailoverStrategy.LOSSLESS);
        var incident = new FailureIncident("cluster", 1, 1, "confirmed");
        org.springframework.test.util.ReflectionTestUtils.setField(incident, "jobStrategy", null);
        assertThat(incident.getJobStrategy()).isEqualTo(FailoverStrategy.LOSSLESS);
        run.snapshotStrategy(null, true);
        assertThat(run.getStrategy()).isEqualTo(FailoverStrategy.LOSSLESS);
        assertThat(run.isDataLossAccepted()).isFalse();
    }

    @Test
    void gtidSupersetIncludesMergedIntervalsAndRejectsDivergence() {
        String id = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        assertThat(GtidSet.parse(id + ":1-4:5-10").contains(GtidSet.parse(id + ":2-9"))).isTrue();
        assertThat(GtidSet.parse(id + ":1-4").contains(GtidSet.parse(id + ":3-8"))).isFalse();
        assertThatThrownBy(() -> GtidSet.parse(id + ":tag:1-3"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
