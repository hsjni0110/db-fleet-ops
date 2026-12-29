package com.dbfleetops.observability.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;

/** 노드별 마지막 부하 관측이다. HA 판단이나 과거 시계열 저장에 사용하지 않는다. */
@Entity
@Getter
public class NodeTelemetrySnapshot {
    @Id private String instanceId;
    private Instant observedAt;

    @Column(columnDefinition = "text")
    private String observationJson;

    protected NodeTelemetrySnapshot() {}

    public NodeTelemetrySnapshot(String instanceId) {
        this.instanceId = instanceId;
    }

    public void update(Instant at, String json) {
        observedAt = at;
        observationJson = json;
    }
}
