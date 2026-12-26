package com.dbfleetops.ha.domain;

import java.time.Duration;

public record HAPolicy(
        boolean enabled,
        Duration interval,
        Duration sqlTimeout,
        Duration freshness,
        int failureThreshold,
        int recoveryThreshold,
        long version,
        FailoverStrategy strategy,
        boolean dataLossAccepted) {
    public static final int MAX_CONSECUTIVE_SAMPLES = 64;

    public HAPolicy(
            boolean enabled,
            Duration interval,
            Duration sqlTimeout,
            Duration freshness,
            int failureThreshold,
            int recoveryThreshold,
            long version) {
        this(
                enabled,
                interval,
                sqlTimeout,
                freshness,
                failureThreshold,
                recoveryThreshold,
                version,
                FailoverStrategy.LOSSLESS,
                false);
    }

    public HAPolicy {
        if (strategy == null) strategy = FailoverStrategy.LOSSLESS;
        // 무손실 정책에는 위험 동의를 남기지 않아 전략을 다시 바꿀 때 명시적 동의를 요구합니다.
        if (strategy == FailoverStrategy.LOSSLESS) dataLossAccepted = false;
        if (strategy == FailoverStrategy.BEST_EFFORT && !dataLossAccepted) {
            throw new IllegalArgumentException("가용성 우선 전략은 데이터 유실 가능성에 명시적 동의가 필요합니다.");
        }
        if (interval == null
                || sqlTimeout == null
                || freshness == null
                || interval.isNegative()
                || interval.isZero()
                || sqlTimeout.isNegative()
                || sqlTimeout.isZero()
                || sqlTimeout.compareTo(interval) >= 0
                || freshness.compareTo(interval) <= 0
                || failureThreshold < 1
                || failureThreshold > MAX_CONSECUTIVE_SAMPLES
                || recoveryThreshold < 1
                || recoveryThreshold > MAX_CONSECUTIVE_SAMPLES
                || version < 1) {
            throw new IllegalArgumentException("관측 주기·제한 시간·신선도·연속 횟수·정책 버전을 확인하세요.");
        }
    }

    public long getIntervalMillis() {
        return interval.toMillis();
    }

    public long getSqlTimeoutMillis() {
        return sqlTimeout.toMillis();
    }

    public long getFreshnessMillis() {
        return freshness.toMillis();
    }

    public static HAPolicy defaults(boolean enabled) {
        return new HAPolicy(
                enabled,
                Duration.ofSeconds(2),
                Duration.ofSeconds(1),
                Duration.ofSeconds(6),
                3,
                2,
                1);
    }
}
