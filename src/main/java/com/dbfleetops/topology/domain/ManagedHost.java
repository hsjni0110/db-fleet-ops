package com.dbfleetops.topology.domain;
import jakarta.persistence.*;
import lombok.Getter;
import java.util.UUID;
@Getter @Entity
public class ManagedHost {
    @Id private String id;
    @Column(nullable=false, unique=true) private Long agentId;
    @Column(unique=true) private String daemonIdentity;
    protected ManagedHost() {
    }
    public ManagedHost(Long agentId, String daemonIdentity) {
        this.id=UUID.randomUUID().toString();
        this.agentId=agentId;
        this.daemonIdentity=daemonIdentity;
    }
    public void attachDaemon(String daemon) {
        this.daemonIdentity=daemon;
    }
}
