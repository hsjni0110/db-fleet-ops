-- 실험 전용 스키마이며 기존 관리 DB에는 실행하지 않는다.
CREATE DATABASE IF NOT EXISTS fleetops_ha_lab;
USE fleetops_ha_lab;
CREATE TABLE IF NOT EXISTS experiment (
  id INT PRIMARY KEY,
  run_id VARCHAR(64) NOT NULL,
  initial_stock INT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS inventory (
  id INT PRIMARY KEY,
  stock INT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS processed_requests (
  request_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
  payload_hash CHAR(64) NOT NULL,
  quantity INT NOT NULL,
  result_json JSON NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS effects (
  effect_id BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
  quantity INT NOT NULL,
  INDEX (request_id)
) ENGINE=InnoDB;
-- 읽기 부하용 별도 데이터: 단일 재고 행 조회만으로 성능을 평가하지 않는다.
CREATE TABLE IF NOT EXISTS read_items (
  id INT PRIMARY KEY,
  quantity INT NOT NULL
) ENGINE=InnoDB;
CREATE USER IF NOT EXISTS 'lab_writer'@'%' IDENTIFIED BY 'lab-only-writer';
GRANT SELECT, INSERT, UPDATE ON fleetops_ha_lab.* TO 'lab_writer'@'%';
CREATE USER IF NOT EXISTS 'lab_reader'@'%' IDENTIFIED BY 'lab-only-reader';
GRANT SELECT ON fleetops_ha_lab.* TO 'lab_reader'@'%';
