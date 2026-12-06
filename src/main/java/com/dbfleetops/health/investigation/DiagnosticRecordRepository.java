package com.dbfleetops.health.investigation;

import org.springframework.data.jpa.repository.JpaRepository;
import java.time.Instant;
import java.util.List;

public interface DiagnosticRecordRepository extends JpaRepository<DiagnosticRecord, Long> {
    List<DiagnosticRecord> findTop200ByDatabaseIdAndKindAndObservedAtBetweenOrderByObservedAtDesc(Long db, String kind, Instant from, Instant to);
    List<DiagnosticRecord> findByDatabaseIdAndKindAndParentIdAndRecordKeyOrderByObservedAtAsc(Long db, String kind, Long parent, String key);
    @org.springframework.data.jpa.repository.Query("select r from DiagnosticRecord r where r.databaseId=:db and r.kind='TRACE' and ((r.traceServerUuid=:uuid and r.traceThreadId in :threads) or r.traceThreadId is null) order by r.observedAt desc")
    List<DiagnosticRecord> findTracesForThreads(@org.springframework.data.repository.query.Param("db") Long db,
            @org.springframework.data.repository.query.Param("uuid") String uuid,
            @org.springframework.data.repository.query.Param("threads") List<Long> threads);
}
