-- 기존 DB·Job·Task·백업 이력을 보존하고 클러스터와 새 물리 사본 이력만 추가한다.
ALTER TABLE operation_job MODIFY COLUMN job_type ENUM('BACKUP','RECOVERY','CONFIGURATION_CHECK','CONFIGURATION_APPLY','INSTANCE_PROVISION','INSTANCE_RETIRE','ARTIFACT_RETIRE','REPLICA_CREATE','REPLICA_RETIRE');
ALTER TABLE operation_task MODIFY COLUMN task_type ENUM('COLLECT_LINUX_STATUS','MYSQL_LOGICAL_BACKUP','MYSQL_RESTORE_VERIFY','MYSQL_RECOVERY_CATALOG','MYSQL_RECOVERY_PLAN','MYSQL_RECOVERY_RESTORE','MYSQL_RECOVERY_REPLAY','MYSQL_RECOVERY_VERIFY','MYSQL_INSTANCE_PROVISION','MYSQL_INSTANCE_RETIRE','MYSQL_ARTIFACT_DELETE','MYSQL_REPLICA_CREATE','MYSQL_REPLICA_RETIRE');

CREATE TABLE database_cluster (
    id VARCHAR(255) PRIMARY KEY,
    primary_instance_id VARCHAR(255) NOT NULL UNIQUE,
    primary_database_id BIGINT,
    host_id VARCHAR(255),
    read_credential_ref VARCHAR(255),
    minimum_replicas INT NOT NULL,
    maximum_replicas INT NOT NULL,
    target_replicas INT NOT NULL,
    topology_version BIGINT NOT NULL,
    proxy_runtime_id VARCHAR(255),
    write_port INT,
    read_port INT
);

CREATE TABLE replica_deployment (
    id VARCHAR(255) PRIMARY KEY,
    cluster_id VARCHAR(255),
    host_id VARCHAR(255),
    source_uuid VARCHAR(255),
    server_id BIGINT NOT NULL,
    job_id BIGINT,
    retire_job_id BIGINT,
    retire_request_id VARCHAR(255),
    drain_timeout_seconds INT NOT NULL,
    state VARCHAR(255),
    runtime_id VARCHAR(255),
    server_uuid VARCHAR(255),
    published_port INT,
    reason VARCHAR(2000),
    evidence_json TEXT,
    observation_json TEXT,
    observed_at DATETIME(6),
    eligible BOOLEAN NOT NULL,
    routing_applied BOOLEAN NOT NULL,
    routing_mode VARCHAR(255),
    routing_observed_at DATETIME(6)
);
