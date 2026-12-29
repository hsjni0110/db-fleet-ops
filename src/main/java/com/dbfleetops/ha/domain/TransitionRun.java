package com.dbfleetops.ha.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Entity
@Getter
public class TransitionRun {
    @Id private String id;
    private String clusterId;

    @Column(unique = true)
    private Long jobId;

    private Long recoveryRunId;
    private boolean excludedDataAccepted;
    private boolean reprocessingAccepted;

    @Column(columnDefinition = "LONGTEXT")
    private String recoveryApprovalJson;

    @Enumerated(EnumType.STRING)
    private TransitionGate.Intent intent;

    private String sourceInstanceId;
    private String sourceUuid;
    private String targetInstanceId;
    private String targetUuid;
    private long topologyVersion;
    private long policyVersion;

    @Enumerated(EnumType.STRING)
    private FailoverStrategy strategy = FailoverStrategy.LOSSLESS;

    @jakarta.persistence.Column(nullable = false, columnDefinition = "boolean default false")
    private boolean dataLossAccepted;

    @jakarta.persistence.Column(nullable = false, columnDefinition = "boolean default false")
    private boolean dataLossPossible;

    private String state = "REQUESTED";
    private boolean mutationStarted;
    private boolean serviceRestored;
    private String protectionState = "PENDING";
    private Long protectionBackupJobId;
    private Instant protectionRestoredAt;

    @Column(length = 2000)
    private String protectionReason;

    private Instant createdAt = Instant.now();
    private Instant serviceRestoredAt;

    @Column(length = 2000)
    private String reason;

    @Column(columnDefinition = "LONGTEXT")
    private String evidenceJson;

    @JsonIgnore private Instant evidenceRecordedAt;

    @JsonIgnore
    @ElementCollection
    @CollectionTable(
            name = "transition_timeline_event",
            joinColumns = @JoinColumn(name = "transition_id"))
    @OrderColumn(name = "event_sequence")
    private List<TransitionTimelineEvent> timelineEvents = new ArrayList<>();

    protected TransitionRun() {}

    public TransitionRun(
            String id,
            String clusterId,
            Long jobId,
            TransitionGate.Intent intent,
            String sourceId,
            String sourceUuid,
            String targetId,
            String targetUuid,
            long topologyVersion,
            long policyVersion) {
        this.id = id;
        this.clusterId = clusterId;
        this.jobId = jobId;
        this.intent = intent;
        this.sourceInstanceId = sourceId;
        this.sourceUuid = sourceUuid;
        this.targetInstanceId = targetId;
        this.targetUuid = targetUuid;
        this.topologyVersion = topologyVersion;
        this.policyVersion = policyVersion;
        record("REQUESTED", state, createdAt, null);
    }

    /** 전략 열이 없던 기존 행은 무손실 우선으로 읽습니다. */
    public FailoverStrategy getStrategy() {
        return strategy == null ? FailoverStrategy.LOSSLESS : strategy;
    }

    /** 자동 전환 요청 생성 시 정책을 고정하며 실행 중에는 변경할 수 없습니다. */
    public void snapshotPolicy(HAPolicy policy) {
        snapshotStrategy(policy.strategy(), policy.dataLossAccepted());
    }

    public void snapshotStrategy(FailoverStrategy strategy, boolean dataLossAccepted) {
        if (mutationStarted || intent != TransitionGate.Intent.HA_FAILOVER)
            throw new IllegalStateException("자동 전환 시작 전 정책만 기록할 수 있습니다.");
        this.strategy = strategy == null ? FailoverStrategy.LOSSLESS : strategy;
        this.dataLossAccepted = this.strategy == FailoverStrategy.BEST_EFFORT && dataLossAccepted;
    }

    /** 자동 전환 작업을 만든 시점의 판단을 보존합니다. 과거 기록의 누락은 소급 생성하지 않습니다. */
    public void recordDecision(String reason, Instant decidedAt) {
        if (intent != TransitionGate.Intent.HA_FAILOVER
                || reason == null
                || decidedAt == null
                || timelineEvents.stream()
                        .anyMatch(event -> event.getPhase().equals("FAILOVER_DECISION"))) return;
        timelineEvents.add(
                0,
                new TransitionTimelineEvent(
                        "FAILOVER_DECISION", "CONFIRMED", sourceInstanceId, decidedAt, reason));
    }

    /** 후보 판단을 실행 시점 그대로 보존합니다. 선택은 승격 완료를 의미하지 않습니다. */
    public void recordCandidateDecision(
            String phase, String status, String instanceId, String reason, Instant at) {
        timelineEvents.add(new TransitionTimelineEvent(phase, status, instanceId, at, reason));
    }

    public void recordDataLossPossible(boolean possible) {
        dataLossPossible = possible;
    }

    public void protectionRestored() {
        protectionState = "PROTECTED";
        protectionReason = "새 Primary 백업·격리 복원·로그 수집과 목표 사본 수 확인 완료";
        if (protectionRestoredAt == null) {
            protectionRestoredAt = Instant.now();
        }
        record("PROTECTION_RESTORED", protectionState, protectionRestoredAt, protectionReason);
    }

    public void bindRecovery(
            Long recoveryRunId,
            boolean excludedDataAccepted,
            boolean reprocessingAccepted,
            String approvalJson) {
        if (this.recoveryRunId != null || approvalJson == null || approvalJson.isBlank()) {
            throw new IllegalStateException("전환 요청의 승인 근거는 한 번만 기록할 수 있습니다.");
        }
        this.recoveryRunId = recoveryRunId;
        this.excludedDataAccepted = excludedDataAccepted;
        this.reprocessingAccepted = reprocessingAccepted;
        this.recoveryApprovalJson = approvalJson;
    }

    public void attachProtectionBackup(Long jobId) {
        protectionBackupJobId = jobId;
    }

    public void protectionPending(String reason) {
        protectionState = "DEGRADED";
        protectionReason = reason;
        record("PROTECTION_PENDING", protectionState, Instant.now(), reason);
    }

    public void beginMutation() {
        mutationStarted = true;
        state = "EXECUTING";
        record("EXECUTING", state, Instant.now(), null);
    }

    public void blocked(String reason, String evidence) {
        state = "BLOCKED";
        this.reason = reason;
        recordEvidence(evidence);
        record(state, state, Instant.now(), reason);
    }

    public void requireInspection(String reason, String evidence) {
        state = "REQUIRES_INSPECTION";
        this.reason = reason;
        recordEvidence(evidence);
        record(state, state, Instant.now(), reason);
    }

    public void restored(String evidence) {
        serviceRestored = true;
        serviceRestoredAt = Instant.now();
        state = "SERVICE_RESTORED";
        protectionState = "DEGRADED";
        recordEvidence(evidence);
        reason = "서비스 재개 · 백업과 사본 수 복원 대기";
        record("SERVICE_RESTORED", state, serviceRestoredAt, reason);
        record("PROTECTION_PENDING", protectionState, serviceRestoredAt, reason);
    }

    private void recordEvidence(String evidence) {
        if (!Objects.equals(evidenceJson, evidence)) {
            evidenceRecordedAt = Instant.now();
        }
        evidenceJson = evidence;
    }

    private void record(String phase, String status, Instant at, String reason) {
        for (int i = timelineEvents.size() - 1; i >= 0; i--) {
            var previous = timelineEvents.get(i);
            if (previous.getPhase().startsWith("PROTECTION_") == phase.startsWith("PROTECTION_")) {
                if (previous.getPhase().equals(phase)
                        && previous.getStatus().equals(status)
                        && Objects.equals(previous.getReason(), reason)) return;
                break;
            }
        }
        timelineEvents.add(
                new TransitionTimelineEvent(phase, status, targetInstanceId, at, reason));
    }
}
