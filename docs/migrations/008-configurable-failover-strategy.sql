-- 기존 정책·전환은 무손실 우선으로 유지하며 자동 전환 활성 상태를 변경하지 않습니다.
ALTER TABLE ha_configuration ADD COLUMN strategy VARCHAR(32) NOT NULL DEFAULT 'LOSSLESS';
ALTER TABLE ha_configuration ADD COLUMN data_loss_accepted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE transition_run ADD COLUMN strategy VARCHAR(32) NOT NULL DEFAULT 'LOSSLESS';
ALTER TABLE transition_run ADD COLUMN data_loss_accepted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE transition_run ADD COLUMN data_loss_possible BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE failure_incident ADD COLUMN job_strategy VARCHAR(32) NOT NULL DEFAULT 'LOSSLESS';
ALTER TABLE failure_incident ADD COLUMN job_data_loss_accepted BOOLEAN NOT NULL DEFAULT FALSE;
