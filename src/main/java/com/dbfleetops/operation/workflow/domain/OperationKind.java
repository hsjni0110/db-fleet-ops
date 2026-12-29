package com.dbfleetops.operation.workflow.domain;

/** 자원 충돌 판정에 사용하는 작업 종류다. 이름은 기존 예약 레코드의 저장 값과 일치한다. */
public enum OperationKind {
    WORKLOAD,
    OBSERVE,
    DIAGNOSE,
    BACKUP,
    RESTORE,
    SEED,
    TRANSITION,
    CONFIGURE,
    RETIRE,
    UNKNOWN
}
