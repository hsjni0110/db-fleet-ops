package com.dbfleetops.recovery;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface RecoveryWorkRepository extends JpaRepository<RecoveryWork, Long> {
    @Query(
            "select w.id from RecoveryWork w where w.status = 'PENDING' and w.runId is null and"
                + " w.id > :afterId order by w.id")
    java.util.List<Long> findPendingPreparationIds(
            Long afterId, org.springframework.data.domain.Pageable page);

    Optional<RecoveryWork> findByJobId(Long jobId);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<RecoveryWork> findByToken(String token);
}
