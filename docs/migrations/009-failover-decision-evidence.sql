-- 자동 전환 요청 당시의 판단을 이후 관측과 분리합니다. 이전 이력은 추측해서 채우지 않습니다.
ALTER TABLE failure_incident ADD COLUMN job_decision_reason VARCHAR(2000);
ALTER TABLE failure_incident ADD COLUMN job_decision_at DATETIME(6);
