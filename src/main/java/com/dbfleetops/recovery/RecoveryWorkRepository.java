package com.dbfleetops.recovery;
import org.springframework.data.jpa.repository.*;
import java.util.Optional;
public interface RecoveryWorkRepository extends JpaRepository<RecoveryWork,Long> {
    Optional<RecoveryWork> findByJobId(Long jobId);
    Optional<RecoveryWork> findByToken(String token);
}
