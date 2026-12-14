package com.dbfleetops.backup.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import lombok.Getter;

import java.time.Duration;
import java.time.Instant;

/** 논리 DB에 연결된 일정이며 실제 출처는 각 백업 실행 때 고정한다. */
@Entity
@Getter
@Table(indexes = @Index(name = "idx_backup_policy_due", columnList = "enabled,nextDueAt"))
public class BackupPolicy {
    @Id private Long databaseId;
    private boolean enabled;
    private long intervalSeconds;
    private int retentionDays;
    private Instant nextDueAt;
    private Long lastJobId;

    protected BackupPolicy() {}

    public BackupPolicy(Long databaseId) {
        this.databaseId = databaseId;
    }

    public void configure(boolean enabled, long intervalSeconds, int retentionDays, Instant now) {
        this.enabled = enabled;
        this.intervalSeconds = intervalSeconds;
        this.retentionDays = retentionDays;
        if (nextDueAt == null || nextDueAt.isBefore(now)) nextDueAt = now;
    }

    public void scheduled(Long jobId, Instant now) {
        lastJobId = jobId;
        // 중단 기간의 백업을 현재 시점에 몰아서 생성하지 않는다.
        nextDueAt = now.plusSeconds(intervalSeconds);
    }

    public boolean isExpired(Instant createdAt, Instant now) {
        return createdAt.plus(Duration.ofDays(retentionDays)).isBefore(now);
    }
}
