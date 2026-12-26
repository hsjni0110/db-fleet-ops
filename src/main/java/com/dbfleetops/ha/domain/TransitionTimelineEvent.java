package com.dbfleetops.ha.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

/** 전환 상태가 실제 변경된 시점의 Controller 근거를 전환과 같은 트랜잭션에 보관합니다. */
@Embeddable
@Getter
public class TransitionTimelineEvent {
    private String id;
    private String phase;
    private String status;
    private String targetInstanceId;
    private Instant occurredAt;
    private Instant recordedAt;

    @Column(length = 2000)
    private String reason;

    protected TransitionTimelineEvent() {}

    TransitionTimelineEvent(
            String phase, String status, String targetInstanceId, Instant at, String reason) {
        this.id = UUID.randomUUID().toString();
        this.phase = phase;
        this.status = status;
        this.targetInstanceId = targetInstanceId;
        this.occurredAt = at;
        this.recordedAt = at;
        this.reason = reason;
    }
}
