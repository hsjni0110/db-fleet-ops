package com.dbfleetops.topology.domain;
import jakarta.persistence.*;
import lombok.Getter;
import java.util.UUID;
@Getter @Entity
public class ManagedHost {
    @Id private String id;
    @Column(nullable=false, unique=true) private Long agentId;
    @Column(unique=true) private String daemonIdentity;
    private double cpuBudget;
    private long memoryBudgetBytes;
    private long storageBudgetBytes;
    public void setBudget(double cpu, long memory, long storage) {
        if(!Double.isFinite(cpu) || cpu<0 || memory<0 || storage<0)
            throw new IllegalArgumentException("자원 예산은 0 이상의 유한 값이어야 합니다.");
        cpuBudget=cpu; memoryBudgetBytes=memory; storageBudgetBytes=storage;
    }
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
