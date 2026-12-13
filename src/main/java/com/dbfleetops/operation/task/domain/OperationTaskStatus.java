package com.dbfleetops.operation.task.domain;

public enum OperationTaskStatus {
    QUEUED, BLOCKED, RECONCILING, RUNNING, SUCCEEDED, FAILED, CANCELLED, TIMED_OUT
}
