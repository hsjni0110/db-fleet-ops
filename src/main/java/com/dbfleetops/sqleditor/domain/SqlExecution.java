package com.dbfleetops.sqleditor.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;
import java.util.Set;

/** 실행 대상과 암호화된 SQL을 고정하며 종료 미확인 요청은 재실행하지 않습니다. */
@Entity
@Getter
public class SqlExecution {
    private static final Set<String> REPORT_STATES =
            Set.of("RUNNING", "SUCCEEDED", "FAILED", "REQUIRES_INSPECTION");
    @Id private String id;
    private Long databaseId;
    private String clusterId;
    private long topologyVersion;
    private String hostId;
    private String instanceId;
    private String runtimeId;
    private String serverUuid;
    private String databaseName;
    private String serviceUsername;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String encryptedSql;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String encryptedResult;

    private String state;
    private Instant createdAt;
    private Instant deadline;
    private boolean runtimeStopped;
    private long lastSequence;
    @Version private long version;

    protected SqlExecution() {}

    public SqlExecution(
            String id,
            Long databaseId,
            String clusterId,
            long topologyVersion,
            String hostId,
            String instanceId,
            String runtimeId,
            String serverUuid,
            String databaseName,
            String serviceUsername,
            String encryptedSql,
            Instant now) {
        this.id = id;
        this.databaseId = databaseId;
        this.clusterId = clusterId;
        this.topologyVersion = topologyVersion;
        this.hostId = hostId;
        this.instanceId = instanceId;
        this.runtimeId = runtimeId;
        this.serverUuid = serverUuid;
        this.databaseName = databaseName;
        this.serviceUsername = serviceUsername;
        this.encryptedSql = encryptedSql;
        this.createdAt = now;
        this.deadline = now.plusSeconds(45);
        this.state = "QUEUED";
    }

    /** 보고 순번과 실제 종료 여부를 확인하며 확정된 결과를 덮어쓰지 않습니다. */
    public boolean report(
            long sequence, String reportedState, boolean stopped, String encryptedResult) {
        if (!REPORT_STATES.contains(reportedState == null ? "" : reportedState))
            throw new IllegalArgumentException("지원하지 않는 SQL 실행 상태입니다.");
        if (sequence <= lastSequence || runtimeStopped) return false;
        if (stopped && "RUNNING".equals(reportedState))
            throw new IllegalArgumentException("실행 중 상태와 종료 확인이 일치하지 않습니다.");
        this.lastSequence = sequence;
        this.state =
                !stopped && !"RUNNING".equals(reportedState)
                        ? "REQUIRES_INSPECTION"
                        : reportedState;
        this.runtimeStopped = stopped;
        this.encryptedResult = encryptedResult;
        return true;
    }
}
