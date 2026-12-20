package com.dbfleetops.topology.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

import lombok.Getter;

/** 관리 Primary와 읽기 사본의 운영 범위를 묶는다. 합의나 선출 권한을 의미하지 않는다. */
@Entity
@Getter
public class DatabaseCluster {
    @Id private String id;

    @Column(nullable = false, unique = true)
    private String primaryInstanceId;

    private Long primaryDatabaseId;
    private String hostId;
    private String readCredentialRef;
    private int minimumReplicas;
    private int maximumReplicas;
    private int targetReplicas;
    private long topologyVersion;
    private String proxyRuntimeId;
    private Integer writePort;
    private Integer readPort;

    protected DatabaseCluster() {}

    public DatabaseCluster(
            String id,
            InstanceDeployment primary,
            String readCredentialRef,
            int minimumReplicas,
            int maximumReplicas) {
        this.id = id;
        this.primaryInstanceId = primary.getId();
        this.primaryDatabaseId = primary.getDatabaseId();
        this.hostId = primary.getHostId();
        this.readCredentialRef = readCredentialRef;
        this.minimumReplicas = minimumReplicas;
        this.maximumReplicas = maximumReplicas;
        this.targetReplicas = minimumReplicas;
        this.topologyVersion = 1;
    }

    public void reserveReplica(int count) {
        targetReplicas = Math.max(targetReplicas, count);
        topologyVersion++;
    }

    public void routingReady(String runtimeId, int writePort, int readPort) {
        this.proxyRuntimeId = runtimeId;
        this.writePort = writePort;
        this.readPort = readPort;
    }

    public void promote(String instanceId) {
        primaryInstanceId = instanceId;
        topologyVersion++;
    }

    public void changed() {
        topologyVersion++;
    }

    public void removedReplica() {
        targetReplicas = Math.max(minimumReplicas, targetReplicas - 1);
        topologyVersion++;
    }
}
