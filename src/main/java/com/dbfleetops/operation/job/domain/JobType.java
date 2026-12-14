package com.dbfleetops.operation.job.domain;

public enum JobType {
    ARTIFACT_RETIRE,
    INSTANCE_PROVISION,
    INSTANCE_RETIRE,
    BACKUP,
    RECOVERY,
    CONFIGURATION_CHECK,
    CONFIGURATION_APPLY
}
