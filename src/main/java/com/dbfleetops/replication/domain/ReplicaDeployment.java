package com.dbfleetops.replication.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

import lombok.Getter;

import java.time.Instant;

/** 생성 전부터 동일 instanceId·볼륨·Job을 유지하고 검증되지 않은 사본을 격리한다. */
@Entity
@Getter
public class ReplicaDeployment {
    private static final java.time.Duration OBSERVATION_FRESHNESS =
            java.time.Duration.ofSeconds(15);
    @Id private String id;
    private String clusterId;
    private String hostId;
    private String sourceUuid;
    private long serverId;
    private Long jobId;
    private Long retireJobId;
    private String retireRequestId;
    private int drainTimeoutSeconds;
    private String state;
    private String runtimeId;
    private String serverUuid;
    private Integer publishedPort;

    @Column(length = 2000)
    private String reason;

    @Column(columnDefinition = "text")
    private String evidenceJson;

    @Column(columnDefinition = "text")
    private String observationJson;

    private Instant observedAt;
    private boolean eligible;
    private boolean routingApplied;
    private String routingMode;
    private Instant routingObservedAt;

    protected ReplicaDeployment() {}

    public ReplicaDeployment(
            String id, String clusterId, String hostId, String sourceUuid, Long jobId) {
        this.id = id;
        this.clusterId = clusterId;
        this.hostId = hostId;
        this.sourceUuid = sourceUuid;
        this.jobId = jobId;
        this.serverId = Long.parseUnsignedLong(id.substring(0, 8), 16);
        if (serverId < 2) {
            serverId += 2;
        }
        this.state = "CREATING";
    }

    /** 관측 성공 여부와 별개로 기존 15초 신선도 기준을 적용합니다. */
    public boolean isObservationFreshAt(Instant now) {
        return observedAt != null && observedAt.isAfter(now.minus(OBSERVATION_FRESHNESS));
    }

    /** 복제·라우팅 관측의 기존 15초 신선도 중 먼저 만료되는 시각이며, 하나라도 미관측이면 null입니다. */
    public Instant eligibilityValidUntil() {
        if (observedAt == null || routingObservedAt == null) return null;
        return (observedAt.isBefore(routingObservedAt) ? observedAt : routingObservedAt)
                .plus(OBSERVATION_FRESHNESS);
    }

    public boolean isEligibleAt(Instant now) {
        return eligible
                && isObservationFreshAt(now)
                && routingApplied
                && "ready".equals(routingMode)
                && routingObservedAt != null
                && routingObservedAt.isAfter(now.minus(OBSERVATION_FRESHNESS));
    }

    public boolean passesReadinessCheck(Instant now) {
        if (!java.util.Set.of("READY", "CATCHING_UP", "DRAINING").contains(state)
                || !eligible
                || observedAt == null
                || !observedAt.isAfter(now.minus(OBSERVATION_FRESHNESS))) {
            return false;
        }
        // 정상 배출과 배출 취소 직후에는 기존 연결을 끝까지 유지한다.
        // 새로운 관측이 실패하면 eligible=false가 되어 즉시 차단된다.
        return "DRAINING".equals(state)
                || (routingApplied
                        && ("ready".equals(routingMode) || "drain".equals(routingMode))
                        && routingObservedAt != null
                        && routingObservedAt.isAfter(now.minus(OBSERVATION_FRESHNESS)));
    }

    public void blocked(String reason) {
        this.state = "BLOCKED";
        this.reason = reason;
        this.eligible = false;
    }

    public void seeded(String runtimeId, String serverUuid, int publishedPort, String evidence) {
        this.runtimeId = runtimeId;
        this.serverUuid = serverUuid;
        this.publishedPort = publishedPort;
        this.evidenceJson = evidence;
        this.state = "CATCHING_UP";
        this.reason = null;
    }

    public void quarantine(String runtimeId, String reason, String evidence) {
        if (runtimeId != null && !runtimeId.isBlank()) {
            this.runtimeId = runtimeId;
        }
        this.state = "QUARANTINED";
        this.eligible = false;
        this.reason = reason;
        this.evidenceJson = evidence;
    }

    public void observe(boolean eligible, String reason, String snapshot, Instant observedAt) {
        this.eligible = eligible;
        this.reason = reason;
        this.observationJson = snapshot;
        this.observedAt = observedAt;
        if (state.equals("CATCHING_UP") || state.equals("READY")) {
            state = isEligibleAt(Instant.now()) ? "READY" : "CATCHING_UP";
        }
    }

    public void routing(boolean applied, String mode, Instant at) {
        routingApplied = applied;
        routingMode = mode;
        routingObservedAt = at;
        if (state.equals("CATCHING_UP") || state.equals("READY")) {
            state = isEligibleAt(Instant.now()) ? "READY" : "CATCHING_UP";
        }
    }

    public String routingState(Instant now) {
        if (routingObservedAt == null) {
            return "PENDING";
        }
        if (routingObservedAt.isBefore(now.minus(OBSERVATION_FRESHNESS))) {
            return "STALE";
        }
        return routingApplied ? "APPLIED" : "ERROR";
    }

    public void drain(Long jobId, String requestId, int timeoutSeconds) {
        this.drainTimeoutSeconds = timeoutSeconds;
        this.retireJobId = jobId;
        this.retireRequestId = requestId;
        this.state = "DRAINING";
    }

    public void cancelDrain() {
        state = "CATCHING_UP";
        reason = "기존 읽기 연결이 남아 축소를 취소했습니다.";
    }

    public void promoted() {
        state = "PRIMARY";
        eligible = false;
        routingApplied = false;
    }

    public void stopped() {
        state = "STOPPED";
        eligible = false;
        publishedPort = null;
    }
}
