-- 실제 INSERT 부하 명세와 종료 확인 이력. 기존 기록을 변경하지 않는다.
CREATE TABLE IF NOT EXISTS workload_run (
    id VARCHAR(255) NOT NULL PRIMARY KEY,
    cluster_id VARCHAR(255), host_id VARCHAR(255), job_id BIGINT,
    credential_ref VARCHAR(255), topology_version BIGINT NOT NULL,
    preview_id VARCHAR(255), kind VARCHAR(32), state VARCHAR(64),
    spec_json LONGTEXT, result_json LONGTEXT, reason VARCHAR(2000),
    created_at DATETIME(6), updated_at DATETIME(6), deadline DATETIME(6),
    stop_requested BOOLEAN NOT NULL, runtime_stopped BOOLEAN NOT NULL,
    last_sequence BIGINT NOT NULL, version BIGINT NOT NULL,
    INDEX idx_workload_active (cluster_id, runtime_stopped)
);
-- 기존 MySQL ENUM은 ddl-auto=update로 확장되지 않을 수 있으므로 직접 비교한다.
-- 기존 값의 순서를 유지하고 새 값만 끝에 추가한다. 이미 반영된 경우 중복 실행하지 않는다.
ALTER TABLE operation_job MODIFY COLUMN job_type ENUM(
    'BACKUP','RECOVERY','CONFIGURATION_CHECK','CONFIGURATION_APPLY',
    'INSTANCE_PROVISION','INSTANCE_RETIRE','ARTIFACT_RETIRE',
    'REPLICA_CREATE','REPLICA_RETIRE','TRANSITION','WORKLOAD'
);
ALTER TABLE operation_reservation MODIFY COLUMN kind ENUM(
    'BACKUP','CONFIGURE','DIAGNOSE','OBSERVE','RESTORE','RETIRE',
    'SEED','TRANSITION','UNKNOWN','WORKLOAD'
);
