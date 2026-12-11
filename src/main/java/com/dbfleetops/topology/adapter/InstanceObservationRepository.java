package com.dbfleetops.topology.adapter;
import com.dbfleetops.topology.domain.InstanceObservation;
import org.springframework.data.jpa.repository.JpaRepository;
public interface InstanceObservationRepository extends JpaRepository<InstanceObservation, Long> {
}
