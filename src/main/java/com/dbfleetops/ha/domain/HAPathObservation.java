package com.dbfleetops.ha.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;

/** 경로별 최신 검증 관측이다. 프로세스가 달라도 대상 식별과 만료 시각을 함께 확인한다. */
@Entity
@Getter
public class HAPathObservation {
    @Id private String id;
    private String instanceId;
    private String serverUuid;
    private String runtimeId;
    private long topologyVersion;
    private long policyVersion;
    private Instant capturedAt;

    @Column(columnDefinition = "text")
    private String pathJson;

    protected HAPathObservation() {}

    public HAPathObservation(String id) {
        this.id = id;
    }

    public void replace(
            String instanceId,
            String serverUuid,
            String runtimeId,
            long topologyVersion,
            long policyVersion,
            Instant capturedAt,
            String pathJson) {
        this.instanceId = instanceId;
        this.serverUuid = serverUuid;
        this.runtimeId = runtimeId;
        this.topologyVersion = topologyVersion;
        this.policyVersion = policyVersion;
        this.capturedAt = capturedAt;
        this.pathJson = pathJson;
    }
}
