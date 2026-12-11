package com.dbfleetops.agent.infra;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.agent.domain.AgentStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AgentRepository extends JpaRepository<Agent, Long> {

    Optional<Agent> findFirstByStatusOrderByLastHeartbeatAtDesc(AgentStatus status);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from Agent a where a.id = :id")
    Optional<Agent> findLockedById(Long id);

    long countByStatus(AgentStatus status);
}
