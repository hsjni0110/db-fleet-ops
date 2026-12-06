package com.dbfleetops.health.investigation;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;

@Entity
@Getter
@Table(indexes = { @Index(name = "diagnostic_db_time", columnList = "databaseId,kind,observedAt"), @Index(name = "diagnostic_trace_scope", columnList = "databaseId,kind,traceServerUuid,traceThreadId") })
public class DiagnosticRecord {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    private Long databaseId;
    private String kind;
    private Long parentId;
    private String recordKey;
    private Instant observedAt;
    private Long traceThreadId;
    private String traceServerUuid;
    void indexTrace(long threadId,String serverUuid) { this.traceThreadId=threadId; this.traceServerUuid=serverUuid; }
    @Lob @Column(columnDefinition = "LONGTEXT") private String payload;
    protected DiagnosticRecord() {}
    DiagnosticRecord(Long databaseId, String kind, Long parentId, String recordKey, String payload) {
        this.databaseId = databaseId; this.kind = kind; this.parentId = parentId;
        this.recordKey = recordKey; this.payload = payload; this.observedAt = Instant.now();
    }
}
