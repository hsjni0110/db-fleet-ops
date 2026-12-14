-- 기존 백업·복구 이력은 변경하지 않고 보호 정책과 산출물 계약을 추가한다.
ALTER TABLE operation_job MODIFY COLUMN job_type ENUM('BACKUP','RECOVERY','CONFIGURATION_CHECK','CONFIGURATION_APPLY','INSTANCE_PROVISION','INSTANCE_RETIRE','ARTIFACT_RETIRE');
ALTER TABLE operation_task MODIFY COLUMN task_type ENUM('COLLECT_LINUX_STATUS','MYSQL_LOGICAL_BACKUP','MYSQL_RESTORE_VERIFY','MYSQL_RECOVERY_CATALOG','MYSQL_RECOVERY_PLAN','MYSQL_RECOVERY_RESTORE','MYSQL_RECOVERY_REPLAY','MYSQL_RECOVERY_VERIFY','MYSQL_INSTANCE_PROVISION','MYSQL_INSTANCE_RETIRE','MYSQL_ARTIFACT_DELETE');
ALTER TABLE recovery_run ADD COLUMN artifacts_released BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE backup_policy (
 database_id BIGINT PRIMARY KEY, enabled BOOLEAN NOT NULL, interval_seconds BIGINT NOT NULL,
 retention_days INT NOT NULL, next_due_at DATETIME(6), last_job_id BIGINT
);
CREATE TABLE backup_artifact (
 id BIGINT PRIMARY KEY, database_id BIGINT, agent_id BIGINT, host_id VARCHAR(255),
 source_instance_id VARCHAR(255), file_path VARCHAR(255), checksum VARCHAR(255),
 source_uuid VARCHAR(255), server_version VARCHAR(255), scope VARCHAR(255), state VARCHAR(255),
 archive_id VARCHAR(255), confirmed_at VARCHAR(255), received_file VARCHAR(255), received_position BIGINT NOT NULL,
 confirmed_file VARCHAR(255), confirmed_position BIGINT NOT NULL, checked_at DATETIME(6), created_at DATETIME(6),
 reason VARCHAR(2000), backup_json LONGTEXT, retire_job_id BIGINT, retire_request_id VARCHAR(255), state_before_retirement VARCHAR(255)
);
CREATE TABLE binlog_segment (
 id VARCHAR(255) PRIMARY KEY, artifact_id BIGINT, archive_id VARCHAR(255), source_uuid VARCHAR(255),
 file_name VARCHAR(255), start_position BIGINT NOT NULL, end_position BIGINT NOT NULL,
 checksum VARCHAR(255), state VARCHAR(255)
);
CREATE TABLE artifact_reference (id VARCHAR(255) PRIMARY KEY, artifact_id BIGINT, owner VARCHAR(255));
CREATE INDEX idx_backup_policy_due ON backup_policy(enabled,next_due_at);
CREATE INDEX idx_backup_artifact_source ON backup_artifact(database_id,agent_id,state,created_at);
CREATE INDEX idx_binlog_artifact ON binlog_segment(artifact_id);
CREATE INDEX idx_artifact_reference ON artifact_reference(artifact_id);
