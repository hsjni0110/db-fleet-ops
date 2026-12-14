package com.dbfleetops.backup.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import lombok.Getter;

import java.time.Instant;

/** 파일 검증과 복원 검증은 별개이며 최초 출처·내용은 덮어쓰지 않는다. */
@Entity
@Getter
@Table(
        indexes =
                @Index(
                        name = "idx_backup_artifact_source",
                        columnList = "databaseId,agentId,state,createdAt"))
public class BackupArtifact {
    @Id private Long id;
    private Long databaseId;
    private Long agentId;
    private String hostId;
    private String sourceInstanceId;
    private String filePath;
    private String checksum;
    private String sourceUuid;
    private String serverVersion;
    private String scope = "SCHEMA";
    private String state;
    private String archiveId;
    private String stateBeforeRetirement;
    private Long retireJobId;
    private String retireRequestId;
    private String confirmedAt;
    private String receivedFile;
    private long receivedPosition;
    private String confirmedFile;
    private long confirmedPosition;
    private Instant checkedAt;
    private Instant createdAt;

    @Column(length = 2000)
    private String reason;

    @Lob private String backupJson;

    protected BackupArtifact() {}

    public BackupArtifact(
            Long id,
            Long databaseId,
            Long agentId,
            String hostId,
            String sourceInstanceId,
            String filePath,
            String checksum,
            String sourceUuid,
            String serverVersion,
            boolean sourceBound,
            String backupJson,
            Instant createdAt) {
        this.id = id;
        this.databaseId = databaseId;
        this.agentId = agentId;
        this.hostId = hostId;
        this.sourceInstanceId = sourceInstanceId;
        this.filePath = filePath;
        this.checksum = checksum;
        this.sourceUuid = sourceUuid;
        this.serverVersion = serverVersion;
        this.backupJson = backupJson;
        this.createdAt = createdAt;
        state = hasVerifiedOrigin(sourceBound) ? "VALIDATED" : "UNKNOWN";
    }

    private boolean hasVerifiedOrigin(boolean sourceBound) {
        return sourceBound
                && sourceUuid != null
                && sourceUuid.matches("[a-fA-F0-9-]{36}")
                && serverVersion != null
                && (serverVersion.startsWith("8.0.") || serverVersion.startsWith("8.4."))
                && checksum != null
                && checksum.matches("[a-f0-9]{64}");
    }

    public void collected(
            String archive,
            String at,
            String receivedFile,
            long received,
            String confirmedFile,
            long confirmed,
            Instant now) {
        archiveId = archive;
        confirmedAt = at;
        this.receivedFile = receivedFile;
        receivedPosition = received;
        this.confirmedFile = confirmedFile;
        confirmedPosition = confirmed;
        checkedAt = now;
        state = "AVAILABLE";
        reason = null;
    }

    public void warning(String reason) {
        this.reason = reason;
    }

    public void invalid(String reason, Instant now) {
        state = "INVALID";
        this.reason = reason;
        checkedAt = now;
    }

    public void deleting(Long jobId, String requestId) {
        stateBeforeRetirement = state;
        state = "DELETING";
        retireJobId = jobId;
        retireRequestId = requestId;
    }

    public void cancelUnstartedRetirement() {
        state = stateBeforeRetirement;
        reason = "정리 실행 전 취소";
    }

    public void deleted() {
        state = "DELETED";
    }
}
