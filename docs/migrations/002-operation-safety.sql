-- 기존 Job/Task 식별자는 유지하고 실행 안전 상태만 추가한다.
ALTER TABLE managed_host ADD COLUMN cpu_budget DOUBLE NOT NULL DEFAULT 0;
ALTER TABLE managed_host ADD COLUMN memory_budget_bytes BIGINT NOT NULL DEFAULT 0;
ALTER TABLE managed_host ADD COLUMN storage_budget_bytes BIGINT NOT NULL DEFAULT 0;
ALTER TABLE operation_task MODIFY COLUMN status ENUM('QUEUED','BLOCKED','RECONCILING','RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT');
ALTER TABLE operation_task ADD COLUMN cancellation_requested BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE operation_job ADD COLUMN cancellation_requested BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE operation_task ADD COLUMN expected_topology_version VARCHAR(255);
ALTER TABLE operation_task ADD COLUMN expected_instance_id VARCHAR(255);
ALTER TABLE operation_job ADD COLUMN expected_topology_version VARCHAR(255);
ALTER TABLE operation_job ADD COLUMN expected_instance_id VARCHAR(255);
CREATE TABLE operation_reservation (
    command_id VARCHAR(255) PRIMARY KEY,
    host_id VARCHAR(255) NOT NULL,
    target_id VARCHAR(255) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    cpu DOUBLE NOT NULL,
    memory_bytes BIGINT NOT NULL,
    storage_bytes BIGINT NOT NULL,
    retained BOOLEAN NOT NULL DEFAULT FALSE,
    uncertain BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_operation_reservation_host ON operation_reservation(host_id);
