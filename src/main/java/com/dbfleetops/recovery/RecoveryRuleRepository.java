package com.dbfleetops.recovery;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface RecoveryRuleRepository extends JpaRepository<RecoveryRule,String> {
    List<RecoveryRule> findByDatabaseIdOrderByIdAsc(Long databaseId);
}
