package com.dbfleetops.ha.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;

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
    }

    public void protectionRestored() {
        protectionState = "PROTECTED";
        protectionReason = "새 Primary 백업·격리 복원·로그 수집과 목표 사본 수 확인 완료";
        if (protectionRestoredAt == null) {
            protectionRestoredAt = Instant.now();
        }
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
    }

    public void beginMutation() {
        mutationStarted = true;
        state = "EXECUTING";
    }

    public void blocked(String reason, String evidence) {
        state = "BLOCKED";
        this.reason = reason;
        evidenceJson = evidence;
    }

    public void requireInspection(String reason, String evidence) {
        state = "REQUIRES_INSPECTION";
        this.reason = reason;
        evidenceJson = evidence;
    }

    public void restored(String evidence) {
        serviceRestored = true;
        serviceRestoredAt = Instant.now();
        state = "SERVICE_RESTORED";
        protectionState = "DEGRADED";
        evidenceJson = evidence;
        reason = "서비스 재개 · 백업과 사본 수 복원 대기";
    }
}
