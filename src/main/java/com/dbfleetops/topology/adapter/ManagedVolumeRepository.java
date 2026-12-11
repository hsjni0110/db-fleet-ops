package com.dbfleetops.topology.adapter;
import com.dbfleetops.topology.domain.ManagedVolume;
import org.springframework.data.jpa.repository.JpaRepository;
public interface ManagedVolumeRepository extends JpaRepository<ManagedVolume, String> {
}
