package com.dbfleetops.operation.workflow.domain;

import jakarta.persistence.*;

import lombok.Getter;

/** 완료 응답이 불명확한 실행의 예약은 종료 상태와 무관하게 유지합니다. */
@Entity
@Getter
public class OperationReservation {
    @Id private String commandId;
    private String hostId;
    private String targetId;

    @Enumerated(EnumType.STRING)
    private OperationKind kind;

    private double cpu;
    private long memoryBytes;
    private long storageBytes;
    private boolean retained;
    private boolean uncertain;

    public void markUncertain() {
        uncertain = true;
    }

    protected OperationReservation() {}

    public OperationReservation(
            String commandId,
            String hostId,
            String targetId,
            OperationKind kind,
            ResourceRequirements resources) {
        this.commandId = commandId;
        this.hostId = hostId;
        this.targetId = targetId;
        this.kind = kind;
        this.cpu = resources.cpu();
        this.memoryBytes = resources.memoryBytes();
        this.storageBytes = resources.storageBytes();
    }

    public void releaseCompute() {
        cpu = 0;
        memoryBytes = 0;
    }

    public void retain() {
        retained = true;
    }
}
