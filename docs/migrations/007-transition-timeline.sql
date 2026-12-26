-- 전환 사건은 전환 상태 변경과 같은 트랜잭션에서 저장한다. 기존 이력의 누락 시각은 생성하지 않는다.
CREATE TABLE transition_timeline_event (
    transition_id VARCHAR(255) NOT NULL,
    event_sequence INT NOT NULL,
    id VARCHAR(255) NOT NULL,
    phase VARCHAR(255) NOT NULL,
    status VARCHAR(255) NOT NULL,
    target_instance_id VARCHAR(255),
    occurred_at DATETIME(6) NOT NULL,
    recorded_at DATETIME(6) NOT NULL,
    reason VARCHAR(2000),
    PRIMARY KEY (transition_id, event_sequence),
    CONSTRAINT fk_transition_timeline FOREIGN KEY (transition_id) REFERENCES transition_run(id)
);

-- 기존 Agent 근거의 수신 시각은 알 수 없으므로 NULL을 유지한다.
ALTER TABLE transition_run ADD COLUMN evidence_recorded_at DATETIME(6);
