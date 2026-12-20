package com.dbfleetops.topology.domain;

import jakarta.persistence.*;

import lombok.Getter;

/** UUID를 아직 모르는 생성 단계부터 실패 자원과 기존 Job을 연결한다. */
@Entity
@Getter
public class InstanceDeployment {
    @Id private String id;
    private String hostId;
    private String profileId;
    private String credentialRef;
    private Long databaseId;
    private Long jobId;
    private String runtimeCommandId;
    private Long retireJobId;
    private String retireRequestId;
    private String state;
    private String stateBeforeRetirement;
    private boolean activeBeforeRetirement;
    private String runtimeId;
    private String serverUuid;
    private Integer publishedPort;

    @Column(length = 2000)
    private String reason;

    protected InstanceDeployment() {}

    public InstanceDeployment(
            String id,
            String hostId,
            String profileId,
            String credentialRef,
            Long databaseId,
            Long jobId) {
        this.id = id;
        this.hostId = hostId;
        this.profileId = profileId;
        this.credentialRef = credentialRef;
        this.databaseId = databaseId;
        this.jobId = jobId;
        this.state = "PROVISIONING";
    }

    public InstanceDeployment(
            String id,
            String hostId,
            String profileId,
            String credentialRef,
            Long databaseId,
            Long jobId,
            String runtimeCommandId) {
        this(id, hostId, profileId, credentialRef, databaseId, jobId);
        org.springframework.util.Assert.hasText(runtimeCommandId, "실제 컨테이너 생성 명령 식별자가 필요합니다.");
        this.runtimeCommandId = runtimeCommandId;
    }

    public String getRuntimeCommandId() {
        // 기존 구축 이력은 Job 번호를 Docker 생성 명령 식별자로 사용했다.
        return runtimeCommandId == null ? jobId.toString() : runtimeCommandId;
    }

    public void available(String runtimeId, String uuid, int port) {
        this.runtimeId = runtimeId;
        this.serverUuid = uuid;
        this.publishedPort = port;
        this.state = "AVAILABLE";
        this.reason = null;
    }

    public void quarantine(String runtimeId, String reason) {
        if (runtimeId != null && !runtimeId.isBlank()) this.runtimeId = runtimeId;
        this.state = "QUARANTINED";
        this.reason = reason;
    }

    public void retiring(Long jobId, String requestId, boolean wasActive) {
        stateBeforeRetirement = state;
        activeBeforeRetirement = wasActive;
        retireJobId = jobId;
        retireRequestId = requestId;
        state = "RETIRING";
    }

    public void cancelUnstartedRetirement() {
        state = stateBeforeRetirement;
    }

    public void stopped() {
        state = "STOPPED";
        publishedPort = null;
    }
}
