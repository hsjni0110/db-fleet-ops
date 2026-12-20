package com.dbfleetops.ha.domain;

import java.time.Duration;

public record HAPolicy(
        boolean enabled,
        Duration interval,
        Duration sqlTimeout,
        Duration freshness,
        int failureThreshold,
        int recoveryThreshold,
        long version) {
    public static final int MAX_CONSECUTIVE_SAMPLES = 64;

    public HAPolicy {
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
