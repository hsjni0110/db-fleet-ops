package com.dbfleetops.topology.domain;

import jakarta.persistence.*;
import lombok.Getter;

/** UUID를 아직 모르는 생성 단계부터 실패 자원과 기존 Job을 연결한다. */
@Entity @Getter
public class InstanceDeployment {
    @Id private String id;
    private String hostId;
    private String profileId;
    private String credentialRef;
    private Long databaseId;
    private Long jobId;
    private Long retireJobId;
    private String retireRequestId;
    private String state;
    private String stateBeforeRetirement;
    private boolean activeBeforeRetirement;
    private String runtimeId;
    private String serverUuid;
    private Integer publishedPort;
    @Column(length=2000) private String reason;
    protected InstanceDeployment() {}
    public InstanceDeployment(String id,String hostId,String profileId,String credentialRef,Long databaseId,Long jobId) {
        this.id=id;this.hostId=hostId;this.profileId=profileId;this.credentialRef=credentialRef;
        this.databaseId=databaseId;this.jobId=jobId;this.state="PROVISIONING";
    }
    public void available(String runtimeId,String uuid,int port) {
        this.runtimeId=runtimeId;this.serverUuid=uuid;this.publishedPort=port;this.state="AVAILABLE";this.reason=null;
    }
    public void quarantine(String runtimeId,String reason) {
        if(runtimeId!=null&&!runtimeId.isBlank()) this.runtimeId=runtimeId;
        this.state="QUARANTINED";this.reason=reason;
    }
    public void retiring(Long jobId,String requestId,boolean wasActive) {
        stateBeforeRetirement=state;activeBeforeRetirement=wasActive;
        retireJobId=jobId;retireRequestId=requestId;state="RETIRING";
    }
    public void cancelUnstartedRetirement() {state=stateBeforeRetirement;}
    public void stopped() {state="STOPPED";publishedPort=null;}
}
