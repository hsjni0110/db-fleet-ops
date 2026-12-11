package com.dbfleetops.topology.domain;
import jakarta.persistence.*;
import lombok.Getter;
import java.time.Instant;
@Getter @Entity
public class InstanceObservation {
    @Id private Long databaseId;
    private String instanceId;
    private String observerHostId;
    private String targetVersion;
    private String status;
    private Instant observedAt;
    protected InstanceObservation() {
    }
    public InstanceObservation(Long databaseId, String instanceId, String hostId, String targetVersion, String status, Instant observedAt) {
        this.databaseId=databaseId;
        this.instanceId=instanceId;
        this.observerHostId=hostId;
        this.targetVersion=targetVersion;
        this.status=status;
        this.observedAt=observedAt;
    }
}
