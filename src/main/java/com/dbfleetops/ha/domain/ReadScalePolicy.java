package com.dbfleetops.ha.domain;

import jakarta.persistence.Embeddable;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

import java.time.Duration;
import java.time.Instant;

/** 읽기 전용 접속점의 연속 계측 구간으로만 증감 의도를 판정한다. */
@Embeddable
public class ReadScalePolicy {
    public static final Duration FRESHNESS = Duration.ofSeconds(30);
    private static final double OUT_UTILIZATION = 0.9;
    private static final double LATENCY_UTILIZATION = 0.7;
    private static final double IN_UTILIZATION = 0.5;

    public enum Action {
        HOLD,
        OUT,
        IN
    }

    public record Sample(
            Instant start,
            Instant end,
            long offered,
            long completed,
            long errors,
            Double p95Millis,
            Long inFlight) {
        public Sample {
            // MySQL/H2 저장 정밀도 차이로 연속 구간이 끊기지 않게 맞춘다.
            if (start != null) start = start.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            if (end != null) end = end.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        }

        public void validate() {
            if (start == null
                    || end == null
                    || !end.isAfter(start)
                    || Duration.between(start, end).compareTo(FRESHNESS) > 0
                    || Duration.between(start, end).toMillis() < 1
                    || inFlight == null
                    || inFlight < 0
                    || offered < 0
                    || completed < 0
                    || errors < 0
                    || errors > completed
                    || (completed > errors && p95Millis == null)
                    || (p95Millis != null && (!Double.isFinite(p95Millis) || p95Millis < 0))) {
                throw new IllegalArgumentException("유효한 30초 이내 읽기 계측 구간과 요청·완료·오류·p95가 필요합니다.");
            }
        }

        public double offeredRate() {
            return offered * 1000.0 / Duration.between(start, end).toMillis();
        }
    }

    public record Decision(Action action, String reason) {}

    private Instant lastMetricEnd;
    private Instant conditionSince;
    private Instant cooldownUntil;

    @Enumerated(EnumType.STRING)
    private Action sustainedAction = Action.HOLD;

    private int scaleOutSeconds = 60;
    private int scaleInSeconds = 600;
    private int cooldownSeconds = 300;

    public void timing(int outSeconds, int inSeconds, int cooldownSeconds) {
        if (outSeconds < 60
                || inSeconds < 600
                || cooldownSeconds < 300
                || outSeconds > 3600
                || inSeconds > 86400
                || cooldownSeconds > 86400) {
            throw new IllegalArgumentException("판단 창은 증설 60초~1시간, 축소 10분~1일, 대기는 5분~1일이어야 합니다.");
        }
        this.scaleOutSeconds = outSeconds;
        this.scaleInSeconds = inSeconds;
        this.cooldownSeconds = cooldownSeconds;
        reset();
    }

    public Decision observe(
            Sample sample,
            Instant now,
            double capacityPerReplica,
            double targetP95Millis,
            int ready,
            int minimum,
            int maximum) {
        sample.validate();
        if (!Double.isFinite(capacityPerReplica)
                || capacityPerReplica <= 0
                || !Double.isFinite(targetP95Millis)
                || targetP95Millis <= 0) {
            throw new IllegalArgumentException("검증된 노드당 처리량과 목표 p95가 필요합니다.");
        }
        if (sample.end().isAfter(now) || sample.end().isBefore(now.minus(FRESHNESS))) {
            reset();
            return hold("계측 시간이 미래이거나 만료되었습니다.");
        }
        if (lastMetricEnd != null && !sample.end().isAfter(lastMetricEnd)) {
            return hold("이미 판단한 계측 구간입니다.");
        }
        boolean continuous = lastMetricEnd != null && sample.start().equals(lastMetricEnd);
        lastMetricEnd = sample.end();
        if (!continuous) reset();
        if (cooldownUntil != null && sample.start().isBefore(cooldownUntil)) {
            reset();
            return hold("성공한 변경 이후 안정화 대기 중입니다.");
        }
        Action candidate =
                candidate(sample, capacityPerReplica, targetP95Millis, ready, minimum, maximum);
        if (candidate == Action.HOLD) {
            reset();
            return hold(sample.errors() > 0 ? "읽기 오류 원인 확인이 필요합니다." : "증감 조건 또는 최소·최대 수 경계입니다.");
        }
        if (candidate != sustainedAction || conditionSince == null) {
            sustainedAction = candidate;
            conditionSince = sample.start();
        }
        int seconds = candidate == Action.OUT ? scaleOutSeconds : scaleInSeconds;
        if (sample.end().isBefore(conditionSince.plusSeconds(seconds))) {
            return hold("읽기 수요의 지속 여부를 관측하고 있습니다.");
        }
        return new Decision(
                candidate, candidate == Action.OUT ? "지속적인 읽기 용량 부족" : "남은 사본으로 처리 가능한 지속 저부하");
    }

    private Action candidate(
            Sample sample, double capacity, double latency, int ready, int minimum, int maximum) {
        if (ready < minimum || sample.errors() > 0) return Action.HOLD;
        double rate = sample.offeredRate();
        if (ready < maximum
                && rate > 0
                && (rate >= ready * capacity * OUT_UTILIZATION
                        || (sample.p95Millis() != null
                                && sample.p95Millis() > latency
                                && rate >= ready * capacity * LATENCY_UTILIZATION))) {
            return Action.OUT;
        }
        if (ready > minimum
                && sample.inFlight() == 0
                && rate < (ready - 1) * capacity * IN_UTILIZATION
                && sample.completed() >= sample.offered()
                && (sample.p95Millis() == null || sample.p95Millis() <= latency)) {
            return Action.IN;
        }
        return Action.HOLD;
    }

    private Decision hold(String reason) {
        return new Decision(Action.HOLD, reason);
    }

    public void reset() {
        conditionSince = null;
        sustainedAction = Action.HOLD;
    }

    public void actionCompleted(Instant now) {
        reset();
        cooldownUntil = now.plusSeconds(cooldownSeconds);
    }
}
