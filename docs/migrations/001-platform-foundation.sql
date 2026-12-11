-- 기존 ID와 이력 테이블을 유지하는 추가형 변경이다. 기존 스키마 백업 후 한 번 적용한다.
-- 이미 Hibernate ddl-auto=update로 적용된 환경에서는 중복 ALTER를 실행하지 않는다.
ALTER TABLE managed_database ADD COLUMN instance_id VARCHAR(255) NULL;
CREATE TABLE managed_host (
 id VARCHAR(255) PRIMARY KEY,
 agent_id BIGINT NOT NULL UNIQUE,
 daemon_identity VARCHAR(255) UNIQUE
);
CREATE TABLE database_instance (
 id VARCHAR(255) PRIMARY KEY,
 server_uuid VARCHAR(255) NOT NULL UNIQUE,
 host_id VARCHAR(255),
 runtime_ref VARCHAR(255),
 purpose VARCHAR(255),
 ownership VARCHAR(255) NOT NULL
);
CREATE TABLE managed_volume (
 id VARCHAR(255) PRIMARY KEY,
 host_id VARCHAR(255) NOT NULL,
 instance_id VARCHAR(255) NOT NULL,
 runtime_ref VARCHAR(255) NOT NULL,
 retention_state VARCHAR(255) NOT NULL
);
CREATE TABLE instance_observation (
 database_id BIGINT PRIMARY KEY,
 instance_id VARCHAR(255),
 observer_host_id VARCHAR(255),
 target_version VARCHAR(255),
 status VARCHAR(255),
 observed_at TIMESTAMP(6)
);
