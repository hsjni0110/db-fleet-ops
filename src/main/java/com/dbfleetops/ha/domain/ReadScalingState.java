package com.dbfleetops.ha.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;

/** 재기동 후에도 진행 명령과 안정화 대기를 보존한다. */
@Entity
@Getter
public class ReadScalingState {
    private static final double COMPARABLE_DEMAND_LOWER = 0.8;
    private static final double COMPARABLE_DEMAND_UPPER = 1.2;
    private static final double REQUIRED_THROUGHPUT_GAIN = 1.1;
    private static final double REQUIRED_LATENCY_RATIO = 0.9;

    @Id private String clusterId;
    private boolean enabled;
    private long policyVersion;
    private String reporterId;

    @Column(length = 1024)
    private String encryptedToken;

    private double capacityPerReplica;
    private double targetP95Millis;
    private int outSeconds = 60;
    private int inSeconds = 600;

    @Column(name = "configured_cooldown_seconds")
    private int cooldownSeconds = 300;

    @Embedded private ReadScalePolicy policy = new ReadScalePolicy();

    @Column(columnDefinition = "LONGTEXT")
    private String sampleJson;

    private Instant metricEnd;
    private long metricTopologyVersion;
    private Long pendingJobId;
    private String pendingInstanceId;
    private String pendingAction;
    private String reason = "자동 확장이 비활성 상태입니다.";
    private boolean expansionPaused;
    private double beforeRate;
    private double beforeCompletedRate;
    private Double beforeP95;
    private Instant evaluateEffectAfter;

    protected ReadScalingState() {}

    public ReadScalingState(String clusterId) {
        this.clusterId = clusterId;
    }

    public void configure(
            boolean enabled,
            String reporterId,
            String encryptedToken,
            double capacity,
            double latency,
            int out,
            int in,
            int cooldown) {
        policy.timing(out, in, cooldown);
        this.enabled = enabled;
        this.reporterId = reporterId;
        this.encryptedToken = encryptedToken;
        capacityPerReplica = capacity;
        targetP95Millis = latency;
        outSeconds = out;
        inSeconds = in;
        cooldownSeconds = cooldown;
        policyVersion++;
        sampleJson = null;
        metricEnd = null;
        expansionPaused = false;
        evaluateEffectAfter = null;
        reason = enabled ? "새 운영 계측을 기다립니다." : "자동 확장이 비활성 상태입니다.";
    }

    public void receive(String json, Instant end, long topologyVersion) {
        if (metricTopologyVersion != topologyVersion) policy.reset();
        sampleJson = json;
        metricEnd = end;
        metricTopologyVersion = topologyVersion;
    }

    public void hold(String reason) {
        this.reason = reason;
        policy.reset();
    }

    public void decision(String reason) {
        this.reason = reason;
    }

    public void started(
            Long jobId,
            String instanceId,
            ReadScalePolicy.Action action,
            ReadScalePolicy.Sample sample) {
        pendingJobId = jobId;
        pendingInstanceId = instanceId;
        pendingAction = action.name();
        beforeRate = sample.offeredRate();
        beforeCompletedRate =
                sample.completed()
                        * 1000.0
                        / java.time.Duration.between(sample.start(), sample.end()).toMillis();
        beforeP95 = sample.p95Millis();
        hold("Replica " + action + " 작업 진행 중 · 추가 변경 보류");
    }

    public void finished(boolean success, Instant now) {
        if (success) {
            policy.actionCompleted(now);
            if ("OUT".equals(pendingAction)) evaluateEffectAfter = now.plusSeconds(cooldownSeconds);
            reason = "변경 성공 · 안정화 관측 중";
        } else {
            expansionPaused = true;
            enabled = false;
            hold("변경 실패 또는 결과 불명 · 운영자 확인 후 정책을 다시 활성화하세요.");
        }
        pendingJobId = null;
        pendingInstanceId = null;
        pendingAction = null;
    }

    public boolean needsEffectCheck() {
        return evaluateEffectAfter != null;
    }

    public void checkEffect(ReadScalePolicy.Sample sample) {
        if (evaluateEffectAfter == null || sample.start().isBefore(evaluateEffectAfter)) return;
        if (sample.errors() > 0) {
            hold("읽기 오류가 있어 증설 효과 비교를 보류합니다.");
            return;
        }
        double demand = sample.offeredRate();
        if (beforeRate <= 0
                || demand < beforeRate * COMPARABLE_DEMAND_LOWER
                || demand > beforeRate * COMPARABLE_DEMAND_UPPER) {
            hold("증설 전후 수요가 달라 효과 비교 대기 · 추가 증설 보류");
            return;
        }
        double completed =
                sample.completed()
                        * 1000.0
                        / java.time.Duration.between(sample.start(), sample.end()).toMillis();
        boolean improved =
                (completed > 0 && completed >= beforeCompletedRate * REQUIRED_THROUGHPUT_GAIN)
                        || (beforeP95 != null
                                && beforeP95 > 0
                                && sample.p95Millis() != null
                                && sample.p95Millis() <= beforeP95 * REQUIRED_LATENCY_RATIO);
        expansionPaused = !improved;
        evaluateEffectAfter = null;
        reason = improved ? "비슷한 수요에서 증설 효과 확인" : "증설 효과 없음 · 추가 증설 보류, 호스트 병목을 확인하세요.";
    }
}
