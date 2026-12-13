-- 기존 DB·Job·Task ID는 유지하고 관리형 구축 기록을 추가한다.
ALTER TABLE operation_job MODIFY COLUMN job_type ENUM('BACKUP','RECOVERY','CONFIGURATION_CHECK','CONFIGURATION_APPLY','INSTANCE_PROVISION','INSTANCE_RETIRE');
ALTER TABLE operation_task MODIFY COLUMN task_type ENUM('COLLECT_LINUX_STATUS','MYSQL_LOGICAL_BACKUP','MYSQL_RESTORE_VERIFY','MYSQL_RECOVERY_CATALOG','MYSQL_RECOVERY_PLAN','MYSQL_RECOVERY_RESTORE','MYSQL_RECOVERY_REPLAY','MYSQL_RECOVERY_VERIFY','MYSQL_INSTANCE_PROVISION','MYSQL_INSTANCE_RETIRE');
CREATE TABLE provisioning_credential (
    id VARCHAR(255) PRIMARY KEY,
    username VARCHAR(255),
    encrypted_password VARCHAR(1000)
);
CREATE TABLE instance_deployment (
    id VARCHAR(255) PRIMARY KEY,
    host_id VARCHAR(255),
    profile_id VARCHAR(255),
    credential_ref VARCHAR(255),
    database_id BIGINT,
    job_id BIGINT,
    retire_job_id BIGINT,
    retire_request_id VARCHAR(255),
    state VARCHAR(255),
    state_before_retirement VARCHAR(255),
    active_before_retirement BOOLEAN NOT NULL DEFAULT FALSE,
    runtime_id VARCHAR(255),
    server_uuid VARCHAR(255),
    published_port INT,
    reason VARCHAR(2000)
);
