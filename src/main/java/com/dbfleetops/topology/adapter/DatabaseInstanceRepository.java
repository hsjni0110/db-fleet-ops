package com.dbfleetops.topology.adapter;
import com.dbfleetops.topology.domain.DatabaseInstance;
import org.springframework.data.jpa.repository.JpaRepository;
public interface DatabaseInstanceRepository extends JpaRepository<DatabaseInstance, String> {
    java.util.Optional<DatabaseInstance> findByServerUuid(String serverUuid);
}
