package com.dbfleetops.recovery;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RecoveryRunRepository extends JpaRepository<RecoveryRun, Long> {
    @org.springframework.data.jpa.repository.Query(
            "select r.id from RecoveryRun r where r.status <> 'STALE' and r.id > :afterId order by"
                + " r.id")
    List<Long> findSynchronizationIds(Long afterId, org.springframework.data.domain.Pageable page);

    List<RecoveryRun> findTop30ByDatabaseIdOrderByCreatedAtDesc(Long databaseId);

    @org.springframework.data.jpa.repository.Lock(
            jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from RecoveryRun r where r.id = :id")
    java.util.Optional<RecoveryRun> findLockedById(Long id);
}
