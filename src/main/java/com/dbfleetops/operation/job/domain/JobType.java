package com.dbfleetops.operation.job.domain;

public enum JobType {
    REPLICA_CREATE,
    REPLICA_RETIRE,
    ARTIFACT_RETIRE,
    INSTANCE_PROVISION,
    INSTANCE_RETIRE,
    BACKUP,
    RECOVERY,
    CONFIGURATION_CHECK,
    CONFIGURATION_APPLY
}
