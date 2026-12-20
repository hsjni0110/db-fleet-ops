-- 기존 출처·백업 이력은 변경하지 않고 장애 사건과 전환 실행 근거를 추가한다.
ALTER TABLE operation_job MODIFY COLUMN job_type ENUM('BACKUP','RECOVERY','CONFIGURATION_CHECK','CONFIGURATION_APPLY','INSTANCE_PROVISION','INSTANCE_RETIRE','ARTIFACT_RETIRE','REPLICA_CREATE','REPLICA_RETIRE','TRANSITION');
ALTER TABLE operation_task MODIFY COLUMN task_type ENUM('COLLECT_LINUX_STATUS','MYSQL_LOGICAL_BACKUP','MYSQL_RESTORE_VERIFY','MYSQL_RECOVERY_CATALOG','MYSQL_RECOVERY_PLAN','MYSQL_RECOVERY_RESTORE','MYSQL_RECOVERY_REPLAY','MYSQL_RECOVERY_VERIFY','MYSQL_INSTANCE_PROVISION','MYSQL_INSTANCE_RETIRE','MYSQL_ARTIFACT_DELETE','MYSQL_REPLICA_CREATE','MYSQL_REPLICA_RETIRE','MYSQL_TRANSITION');

ALTER TABLE instance_deployment ADD COLUMN runtime_command_id VARCHAR(255);

ALTER TABLE recovery_run
    ADD COLUMN approved_at DATETIME(6),
    ADD COLUMN approval_expires_at DATETIME(6),
    ADD COLUMN approval_cluster_id VARCHAR(255),
    ADD COLUMN approval_topology_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN approval_candidate_id VARCHAR(255),
    ADD COLUMN approval_candidate_version VARCHAR(255);

CREATE TABLE ha_configuration (
    cluster_id VARCHAR(255) PRIMARY KEY,
    enabled BOOLEAN NOT NULL,
    policy_version BIGINT NOT NULL,
    interval_millis BIGINT NOT NULL DEFAULT 2000,
    sql_timeout_millis BIGINT NOT NULL DEFAULT 1000,
    freshness_millis BIGINT NOT NULL DEFAULT 6000,
    failure_threshold INT NOT NULL DEFAULT 3,
    recovery_threshold INT NOT NULL DEFAULT 2
);

CREATE TABLE failure_incident (
    id VARCHAR(255) PRIMARY KEY,
    open_key VARCHAR(255) UNIQUE,
    cluster_id VARCHAR(255),
    topology_version BIGINT NOT NULL,
    policy_version BIGINT NOT NULL,
    job_policy_version BIGINT NOT NULL,
    job_id BIGINT UNIQUE,
    state VARCHAR(255),
    mutation_started BOOLEAN NOT NULL,
    observed_at DATETIME(6),
    reason VARCHAR(2000)
);

CREATE TABLE failure_incident_probe_ids (
    failure_incident_id VARCHAR(255) NOT NULL,
    probe_ids VARCHAR(255),
    CONSTRAINT fk_incident_probe FOREIGN KEY (failure_incident_id) REFERENCES failure_incident(id)
);

CREATE TABLE transition_run (
    id VARCHAR(255) PRIMARY KEY,
    cluster_id VARCHAR(255),
    job_id BIGINT UNIQUE,
    recovery_run_id BIGINT,
    excluded_data_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    reprocessing_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    recovery_approval_json LONGTEXT,
    intent ENUM('HA_FAILOVER','PLANNED_SWITCHOVER','PITR_CUTOVER'),
    source_instance_id VARCHAR(255),
    source_uuid VARCHAR(255),
    target_instance_id VARCHAR(255),
    target_uuid VARCHAR(255),
    topology_version BIGINT NOT NULL,
    policy_version BIGINT NOT NULL,
    state VARCHAR(255),
    mutation_started BOOLEAN NOT NULL,
    service_restored BOOLEAN NOT NULL,
    protection_state VARCHAR(255),
    protection_reason VARCHAR(2000),
    protection_backup_job_id BIGINT,
    protection_restored_at DATETIME(6),
    created_at DATETIME(6),
    service_restored_at DATETIME(6),
    reason VARCHAR(2000),
    evidence_json LONGTEXT
);
