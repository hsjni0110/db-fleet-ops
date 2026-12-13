package com.dbfleetops.topology.domain;
import jakarta.persistence.*;
import lombok.Getter;
import java.util.UUID;
@Getter @Entity
public class DatabaseInstance {
    @Id private String id;
    @Column(nullable=false, unique=true) private String serverUuid;
    private String hostId;
    private String runtimeRef;
    private String purpose;
    @Column(nullable=false) private String ownership;
    protected DatabaseInstance() {
    }
    public static DatabaseInstance recovery(String id, String hostId, String runtimeRef, String uuid) {
        var i=new DatabaseInstance();
        i.id=id;
        i.hostId=hostId;
        i.runtimeRef=runtimeRef;
        i.serverUuid=uuid;
        i.purpose="RECOVERY";
        i.ownership="FLEETOPS_MANAGED";
        return i;
    }
    public static DatabaseInstance managed(String id,String host,String runtime,String uuid) {
        var i=recovery(id,host,runtime,uuid); i.purpose="SERVICE"; return i;
    }
    public static DatabaseInstance external(String uuid) {
        var i=new DatabaseInstance();
        i.id=UUID.randomUUID().toString();
        i.serverUuid=uuid;
        i.ownership="EXTERNAL";
        return i;
    }
}
