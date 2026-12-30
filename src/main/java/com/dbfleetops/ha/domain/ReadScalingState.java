package com.dbfleetops.ha.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;

/** 재기동 후에도 진행 명령과 안정화 대기를 보존한다. */
@Entity
@Getter
public class ReadScalingState {
    @Id private String clusterId;
    private boolean enabled;
    private long policyVersion;
    private Double scaleOutCpuPercent;
    private Double scaleInCpuPercent;
    private Double scaleOutDiskReadMiB;
    private String metricSource;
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
    private String lastScaleOutBlockedReason;
    private Instant lastScaleOutBlockedAt;
    private double beforeRate;
    private double beforeCpuPercent;
    private Double beforeDiskReadMiB;
    private Instant evaluateEffectAfter;
    private String expansionEffectReason;

    protected ReadScalingState() {}

    public ReadScalingState(String clusterId) {
        this.clusterId = clusterId;
    }

    public void configure(
            boolean enabled,
            double outCpu,
            double inCpu,
            double readMiB,
            int out,
            int in,
            int cooldown) {
        if (pendingJobId != null) throw new IllegalArgumentException("Replica 변경 작업이 끝난 뒤 설정하세요.");
        ReadScalePolicy.validateThresholds(outCpu, inCpu, readMiB);
        policy.timing(out, in, cooldown);
        this.enabled = enabled;
        scaleOutCpuPercent = outCpu;
        scaleInCpuPercent = inCpu;
        scaleOutDiskReadMiB = readMiB;
        metricSource = "AGENT_RESOURCES";
        outSeconds = out;
        inSeconds = in;
        cooldownSeconds = cooldown;
        policyVersion++;
        sampleJson = null;
        metricEnd = null;
        expansionPaused = false;
        evaluateEffectAfter = null;
        expansionEffectReason = null;
        reason = enabled ? "Agent의 새 부하 관측 대기" : "자동 확장 비활성";
    }

    public boolean usesAgentResources() {
        return "AGENT_RESOURCES".equals(metricSource);
    }

    public double outCpu() {
        return scaleOutCpuPercent == null ? 70 : scaleOutCpuPercent;
    }

    public double inCpu() {
        return scaleInCpuPercent == null ? 25 : scaleInCpuPercent;
    }

    public double outReadMiB() {
        return scaleOutDiskReadMiB == null ? 0 : scaleOutDiskReadMiB;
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

    /** 증설 조건 충족 후 실행이 차단된 원인을 보존하며 연속 부하 관측은 초기화하지 않는다. */
    public void blockExpansion(String reason, Instant at) {
        this.reason = reason;
        lastScaleOutBlockedReason = reason;
        lastScaleOutBlockedAt = at;
    }

    public void started(
            Long jobId,
            String instanceId,
            ReadScalePolicy.Action action,
            ReadScalePolicy.Sample sample) {
        pendingJobId = jobId;
        pendingInstanceId = instanceId;
        pendingAction = action.name();
        beforeRate = sample.selectPerSecond();
        beforeCpuPercent = sample.maxCpuPercent();
        beforeDiskReadMiB = sample.maxDiskReadMiBPerSecond();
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
        if (evaluateEffectAfter == null) return;
        if (sample.selectPerSecond() == 0
                && sample.activeQueries() == 0
                && sample.maxCpuPercent() < inCpu()) {
            evaluateEffectAfter = null;
            expansionEffectReason = null;
            return;
        }
        if (sample.end().isBefore(evaluateEffectAfter)) return;
        // 처리량이 크게 달라진 구간을 증설 효과로 오인하지 않는다.
        if (beforeRate > 0
                && (sample.selectPerSecond() < beforeRate * 0.8
                        || sample.selectPerSecond() > beforeRate * 1.2)) {
            expansionEffectReason = "읽기량 변화로 증설 전후 효과 비교 대기";
            return;
        }
        boolean cpuImproved =
                beforeCpuPercent >= outCpu() && sample.maxCpuPercent() < beforeCpuPercent * 0.9;
        boolean diskImproved =
                outReadMiB() > 0
                        && beforeDiskReadMiB != null
                        && beforeDiskReadMiB >= outReadMiB()
                        && sample.maxDiskReadMiBPerSecond() != null
                        && sample.maxDiskReadMiBPerSecond() < beforeDiskReadMiB * 0.9;
        expansionPaused = !cpuImproved && !diskImproved;
        evaluateEffectAfter = null;
        expansionEffectReason =
                expansionPaused ? "증설 후 자원 부하 개선 없음 · 추가 증설 보류" : "증설 후 자원 부하 감소 확인";
    }
}
