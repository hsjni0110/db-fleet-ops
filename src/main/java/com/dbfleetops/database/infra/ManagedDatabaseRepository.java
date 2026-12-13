package com.dbfleetops.database.infra;

import com.dbfleetops.database.domain.ManagedDatabase;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ManagedDatabaseRepository extends JpaRepository<ManagedDatabase, Long> {
    @org.springframework.data.jpa.repository.Query("select (count(d)>0) from InstanceDeployment d where d.databaseId=:id")
    boolean hasManagedDeployment(Long id);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select d from ManagedDatabase d where d.id = :id")
    java.util.Optional<ManagedDatabase> findLockedById(Long id);
}