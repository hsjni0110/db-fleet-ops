package com.dbfleetops.topology.adapter;
import com.dbfleetops.topology.domain.ManagedHost;
import org.springframework.data.jpa.repository.JpaRepository;
public interface ManagedHostRepository extends JpaRepository<ManagedHost, String> {
    java.util.Optional<ManagedHost> findByAgentId(Long agentId);
    java.util.Optional<ManagedHost> findByDaemonIdentity(String daemonIdentity);
}
