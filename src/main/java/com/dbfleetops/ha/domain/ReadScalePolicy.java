package com.dbfleetops.ha.domain;

import jakarta.persistence.Embeddable;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

import java.time.Duration;
import java.time.Instant;

/** Agent가 관측한 Replica 부하가 연속 유지될 때만 한 대씩 증감한다. */
@Embeddable
public class ReadScalePolicy {
    public static final Duration FRESHNESS = Duration.ofSeconds(15);

    public enum Action {
        HOLD,
        OUT,
        IN
    }

    /** CPU는 할당 코어 대비 비율, Disk Read는 Replica당 최대 MiB/s다. */
    public record Sample(
            Instant end,
            double averageCpuPercent,
            double maxCpuPercent,
            Double maxDiskReadMiBPerSecond,
            double selectPerSecond,
            double activeQueries,
            double hostCpuPercent,
            double hostMemoryAvailableBytes) {
        public Sample {
            if (end != null) end = end.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        }

        public void validate() {
            if (end == null) throw new IllegalArgumentException("관측 시각이 필요합니다.");
            if (maxDiskReadMiBPerSecond != null
                    && (!Double.isFinite(maxDiskReadMiBPerSecond) || maxDiskReadMiBPerSecond < 0))
                throw new IllegalArgumentException("잘못된 Disk Read 관측");
            for (double value :
                    new double[] {
                        averageCpuPercent,
                        maxCpuPercent,
                        selectPerSecond,
                        activeQueries,
                        hostCpuPercent,
                        hostMemoryAvailableBytes
                    }) {
                if (!Double.isFinite(value) || value < 0)
                    throw new IllegalArgumentException("유효한 Agent 부하 관측이 필요합니다.");
            }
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

    public void timing(int out, int in, int cooldown) {
        if (out < 60 || out > 3600 || in < 600 || in > 86400 || cooldown < 300 || cooldown > 86400)
            throw new IllegalArgumentException(
                    "증설 60~3600초, 축소 600~86400초, Cooldown 300~86400초가 필요합니다.");
        scaleOutSeconds = out;
        scaleInSeconds = in;
        cooldownSeconds = cooldown;
        reset();
    }

    public Decision observe(
            Sample sample,
            Instant now,
            double outCpu,
            double inCpu,
            double outReadMiB,
            int ready,
            int minimum,
            int maximum) {
        sample.validate();
        validateThresholds(outCpu, inCpu, outReadMiB);
        if (sample.end().isAfter(now.plusSeconds(2))
                || sample.end().isBefore(now.minus(FRESHNESS))) {
            reset();
            return hold("Agent 관측이 만료되었습니다.");
        }
        if (lastMetricEnd != null && !sample.end().isAfter(lastMetricEnd))
            return hold("다음 Agent 관측 대기");
        if (lastMetricEnd == null
                || Duration.between(lastMetricEnd, sample.end()).compareTo(FRESHNESS) > 0) reset();
        lastMetricEnd = sample.end();
        Action candidate = candidate(sample, outCpu, inCpu, outReadMiB, ready, minimum, maximum);
        if (candidate == Action.OUT && cooldownUntil != null && now.isBefore(cooldownUntil)) {
            reset();
            return hold("변경 완료 후 Cooldown 대기");
        }
        if (candidate == Action.HOLD) {
            reset();
            return hold("부하가 증감 기준에 도달하지 않았거나 Replica 수 제한에 도달했습니다.");
        }
        if (candidate != sustainedAction || conditionSince == null) {
            sustainedAction = candidate;
            conditionSince = sample.end();
        }
        int seconds = candidate == Action.OUT ? scaleOutSeconds : scaleInSeconds;
        if (Duration.between(conditionSince, sample.end()).getSeconds() < seconds)
            return hold(
                    (candidate == Action.OUT ? "증설" : "축소")
                            + " 조건 유지 "
                            + Duration.between(conditionSince, sample.end()).getSeconds()
                            + "초 / "
                            + seconds
                            + "초");
        return new Decision(
                candidate,
                candidate == Action.OUT ? "Replica의 지속적인 자원 부하" : "남은 Replica로 처리 가능한 지속 저부하");
    }

    public static void validateThresholds(double outCpu, double inCpu, double readMiB) {
        if (!Double.isFinite(outCpu)
                || !Double.isFinite(inCpu)
                || !Double.isFinite(readMiB)
                || inCpu <= 0
                || outCpu > 100
                || outCpu <= inCpu
                || readMiB < 0)
            throw new IllegalArgumentException("0 < 축소 CPU < 증설 CPU ≤ 100, Disk Read ≥ 0이어야 합니다.");
    }

    private Action candidate(
            Sample s,
            double outCpu,
            double inCpu,
            double readMiB,
            int ready,
            int minimum,
            int maximum) {
        if (ready < minimum || ready == 0) return Action.HOLD;
        // 복제 적용만 바쁜 노드를 확장하지 않도록 사용자 읽기 활동을 함께 확인한다.
        if (ready < maximum
                && s.selectPerSecond() > 0
                && (s.maxCpuPercent() >= outCpu
                        || (readMiB > 0
                                && s.maxDiskReadMiBPerSecond() != null
                                && s.maxDiskReadMiBPerSecond() >= readMiB))) return Action.OUT;
        // 저부하와 실행 중 쿼리 유무만으로 축소를 판단한다. 최소 사본 수는 유지한다.
        if (ready > minimum && s.activeQueries() == 0 && s.maxCpuPercent() < inCpu)
            return Action.IN;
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
