package com.dbfleetops.backup.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import lombok.Getter;

/** 하나의 불변 아카이브 안에 포함된 확정 파일 범위다. */
@Entity
@Getter
@Table(indexes = @Index(name = "idx_binlog_artifact", columnList = "artifactId"))
public class BinlogSegment {
    @Id private String id;
    private Long artifactId;
    private String archiveId;
    private String sourceUuid;
    private String fileName;
    private long startPosition;
    private long endPosition;
    private String checksum;
    private String state;

    protected BinlogSegment() {}

    public BinlogSegment(
            Long artifactId,
            String archiveId,
            String sourceUuid,
            String fileName,
            long startPosition,
            long endPosition,
            String checksum) {
        id = artifactId + ":" + archiveId + ":" + fileName;
        this.artifactId = artifactId;
        this.archiveId = archiveId;
        this.sourceUuid = sourceUuid;
        this.fileName = fileName;
        this.startPosition = startPosition;
        this.endPosition = endPosition;
        this.checksum = checksum;
        state = "AVAILABLE";
    }
}
