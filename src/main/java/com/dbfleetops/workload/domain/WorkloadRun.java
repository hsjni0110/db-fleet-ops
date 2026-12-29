package com.dbfleetops.workload.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;
import java.util.Set;

/** 실행 명세와 단조 증가 보고를 보존합니다. 결과 미확정 실행을 자동으로 재시작하지 않습니다. */
@Entity
@Getter
public class WorkloadRun {
    public enum Kind {
        INSPECT,
        PREVIEW,
        RUN
    }

    public static final int REPORT_GRACE_SECONDS = 15;

    private static final Set<String> REPORT_STATES =
            Set.of("RUNNING", "SUCCEEDED", "STOPPED", "FAILED", "REQUIRES_INSPECTION");
    @Id private String id;
    private String clusterId;
    private String hostId;
    private Long jobId;
    private String credentialRef;
    private long topologyVersion;
    private String previewId;

    @Enumerated(EnumType.STRING)
    private Kind kind;

    private String state;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String specJson;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String resultJson;

    @Column(length = 2000)
    private String reason;

    private Instant createdAt;
    private Instant updatedAt;
    private Instant deadline;
    private boolean stopRequested;
    private boolean runtimeStopped;
    private long lastSequence;
    @Version private long version;

    protected WorkloadRun() {}

    public WorkloadRun(
            String id,
            String clusterId,
            String hostId,
            Long jobId,
            String credentialRef,
            long topologyVersion,
            Kind kind,
            String specJson,
            String previewId,
            Instant now,
            Instant deadline) {
        this.id = id;
        this.clusterId = clusterId;
        this.hostId = hostId;
        this.jobId = jobId;
        this.credentialRef = credentialRef;
        this.topologyVersion = topologyVersion;
        this.kind = kind;
        this.specJson = specJson;
        this.previewId = previewId;
        this.createdAt = now;
        this.updatedAt = now;
        this.deadline = deadline;
        this.state = "QUEUED";
    }

    /** 종료를 요청해도 이미 커밋된 데이터와 진행 중인 결과를 성공 또는 실패로 추정하지 않습니다. */
    public void requestStop(Instant now) {
        if (runtimeStopped) return;
        stopRequested = true;
        updatedAt = now;
    }

    public void expire(Instant now) {
        if (runtimeStopped || !now.isAfter(deadline.plusSeconds(REPORT_GRACE_SECONDS))) return;
        state = "REQUIRES_INSPECTION";
        reason = "Runner 종료 또는 최종 결과 미확인";
        requestStop(now);
    }

    /** 오래된 보고와 종료 후 보고를 무시합니다. 종료 확인 없는 완료 보고는 미확정 상태로 남깁니다. */
    public boolean report(
            long sequence,
            String reportedState,
            String result,
            String message,
            boolean stopped,
            Instant now) {
        if (reportedState == null || !REPORT_STATES.contains(reportedState))
            throw new IllegalArgumentException("지원하지 않는 보고 상태입니다.");
        if (sequence <= lastSequence || runtimeStopped) return false;
        if (stopped && "RUNNING".equals(reportedState))
            throw new IllegalArgumentException("실행 중 상태와 종료 확인이 일치하지 않습니다.");
        lastSequence = sequence;
        state =
                !stopped && !"RUNNING".equals(reportedState)
                        ? "REQUIRES_INSPECTION"
                        : reportedState;
        if (kind != Kind.RUN || !"{}".equals(result) || resultJson == null) resultJson = result;
        reason = message;
        runtimeStopped = stopped;
        updatedAt = now;
        if (!stopped && now.isAfter(deadline)) requestStop(now);
        return true;
    }
}
