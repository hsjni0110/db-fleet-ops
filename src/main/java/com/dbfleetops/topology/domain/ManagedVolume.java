package com.dbfleetops.topology.domain;
import jakarta.persistence.*;
import lombok.Getter;
@Getter @Entity
public class ManagedVolume {
    @Id private String id;
    @Column(nullable=false) private String hostId;
    @Column(nullable=false) private String instanceId;
    @Column(nullable=false) private String runtimeRef;
    @Column(nullable=false) private String retentionState;
    public void requireInspection() { this.retentionState="REQUIRES_INSPECTION"; }
    protected ManagedVolume() {
    }
    public ManagedVolume(String id, String hostId, String instanceId, String runtimeRef) {
        this.id=id;
        this.hostId=hostId;
        this.instanceId=instanceId;
        this.runtimeRef=runtimeRef;
        this.retentionState="RETAINED";
    }
}
