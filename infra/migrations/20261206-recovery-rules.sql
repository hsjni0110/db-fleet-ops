-- DB-scoped recovery rules. Existing backup verification profiles remain unchanged.
CREATE TABLE IF NOT EXISTS recovery_rule (
    id VARCHAR(255) NOT NULL PRIMARY KEY,
    database_id BIGINT NOT NULL,
    name VARCHAR(120) NOT NULL,
    query_text VARCHAR(8000) NOT NULL
);
CREATE INDEX idx_recovery_rule_database ON recovery_rule(database_id);
