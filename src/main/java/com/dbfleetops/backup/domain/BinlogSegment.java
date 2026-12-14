package com.dbfleetops.backup.domain;

import jakarta.persistence.*;
import lombok.Getter;

/** 하나의 불변 아카이브 안에 포함된 확정 파일 범위다. */
@Entity @Getter
@Table(indexes=@Index(name="idx_binlog_artifact",columnList="artifactId"))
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
    public BinlogSegment(Long artifactId,String archive,String uuid,String file,long start,long end,String checksum) {
        id=artifactId+":"+archive+":"+file;this.artifactId=artifactId;archiveId=archive;sourceUuid=uuid;fileName=file;startPosition=start;endPosition=end;this.checksum=checksum;state="AVAILABLE";
    }
}
