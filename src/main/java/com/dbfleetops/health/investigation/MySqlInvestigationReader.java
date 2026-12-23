package com.dbfleetops.health.investigation;

import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;

import org.springframework.stereotype.Component;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Component
public class MySqlInvestigationReader {
    private static final int CONNECT_TIMEOUT_MILLIS = 3_000;
    private static final int SOCKET_TIMEOUT_MILLIS = 5_000;
    private static final int QUERY_TIMEOUT_SECONDS = 4;
    private static final int MAX_EVIDENCE_ROWS = 500;
    private static final int MAX_DIGEST_ROWS = 100;
    private final CredentialCipher cipher;

    public MySqlInvestigationReader(CredentialCipher cipher) {
        this.cipher = cipher;
    }

    Connection connect(ManagedDatabase db, DatabaseCredential credential) throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://"
                        + db.getHost()
                        + ":"
                        + db.getPort()
                        + "/"
                        + db.getDatabaseName()
                        + "?connectTimeout="
                        + CONNECT_TIMEOUT_MILLIS
                        + "&socketTimeout="
                        + SOCKET_TIMEOUT_MILLIS
                        + "&allowMultiQueries=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                credential.getUsername(),
                cipher.decrypt(credential.getEncryptedPassword()));
    }

    DiagnosticEvidence query(
            Connection connection, String question, String sql, Object... parameters) {
        Instant at = Instant.now();
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setMaxRows(MAX_EVIDENCE_ROWS);
            for (int i = 0; i < parameters.length; i++) statement.setObject(i + 1, parameters[i]);
            try (var rs = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                var meta = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        Object value = rs.getObject(i);
                        if (value instanceof Timestamp timestamp)
                            value = timestamp.toInstant().toString();
                        if (value instanceof java.time.LocalDateTime local)
                            value = local.toInstant(java.time.ZoneOffset.UTC).toString();
                        row.put(meta.getColumnLabel(i), value);
                    }
                    rows.add(row);
                }
                return new DiagnosticEvidence(
                        question,
                        rows.isEmpty() ? "EMPTY" : "OK",
                        rows.size() == MAX_EVIDENCE_ROWS
                                ? "최대 " + MAX_EVIDENCE_ROWS + "행 표본입니다."
                                : "",
                        at,
                        sql,
                        Arrays.asList(parameters),
                        rows);
            }
        } catch (SQLException e) {
            String status =
                    switch (e.getErrorCode()) {
                        case 1044, 1045, 1142, 1227 -> "PERMISSION_DENIED";
                        case 1094 -> "ENDED";
                        case 1146, 1289, 1235 -> "UNSUPPORTED";
                        default -> "ERROR";
                    };
            return new DiagnosticEvidence(
                    question,
                    status,
                    "MySQL " + e.getErrorCode() + ": " + e.getMessage(),
                    at,
                    sql,
                    Arrays.asList(parameters),
                    List.of());
        }
    }

    static final String IDENTITY =
            "SELECT @@server_uuid AS serverUuid, TIMESTAMPADD(SECOND, -CAST(VARIABLE_VALUE AS"
                + " SIGNED), UTC_TIMESTAMP()) AS bootAt FROM performance_schema.global_status WHERE"
                + " VARIABLE_NAME='Uptime'";
    static final String CONSUMERS =
            "SELECT NAME, ENABLED FROM performance_schema.setup_consumers WHERE NAME IN"
                + " ('global_instrumentation','thread_instrumentation','events_statements_current','events_statements_history','events_statements_history_long')";
    static final String LOCKS =
            """
SELECT w.REQUESTING_THREAD_ID AS waitingThreadId, wt.PROCESSLIST_ID AS waitingSessionId,
  w.REQUESTING_EVENT_ID AS waitingEventId, w.REQUESTING_ENGINE_TRANSACTION_ID AS waitingTransactionId,
  w.BLOCKING_THREAD_ID AS blockingThreadId, bt.PROCESSLIST_ID AS blockingSessionId,
  w.BLOCKING_ENGINE_TRANSACTION_ID AS blockingTransactionId,
  x.trx_wait_started AS waitStartedAt, y.trx_started AS transactionStartedAt,
  y.trx_query AS blockingSql, wt.PROCESSLIST_INFO AS waitingSql,
  r.OBJECT_SCHEMA AS schemaName, r.OBJECT_NAME AS tableName, r.INDEX_NAME AS indexName,
  r.LOCK_MODE AS waitingLockMode, b.LOCK_MODE AS blockingLockMode,
  r.LOCK_DATA AS lockData, w.REQUESTING_ENGINE_LOCK_ID AS waitingLockId,
  w.BLOCKING_ENGINE_LOCK_ID AS blockingLockId
FROM performance_schema.data_lock_waits w
LEFT JOIN performance_schema.threads wt ON wt.THREAD_ID=w.REQUESTING_THREAD_ID
LEFT JOIN performance_schema.threads bt ON bt.THREAD_ID=w.BLOCKING_THREAD_ID
LEFT JOIN information_schema.innodb_trx x ON x.trx_id=w.REQUESTING_ENGINE_TRANSACTION_ID
LEFT JOIN information_schema.innodb_trx y ON y.trx_id=w.BLOCKING_ENGINE_TRANSACTION_ID
LEFT JOIN performance_schema.data_locks r ON r.ENGINE=w.ENGINE AND r.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
LEFT JOIN performance_schema.data_locks b ON b.ENGINE=w.ENGINE AND b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID
WHERE w.ENGINE='INNODB'
""";
    static final String TRANSACTIONS =
            """
SELECT x.trx_id AS transactionId, x.trx_mysql_thread_id AS sessionId, t.THREAD_ID AS threadId,
  x.trx_started AS startedAt, x.trx_wait_started AS waitStartedAt, x.trx_state AS state,
  x.trx_query AS sqlText FROM information_schema.innodb_trx x
LEFT JOIN performance_schema.threads t ON t.PROCESSLIST_ID=x.trx_mysql_thread_id
ORDER BY x.trx_started
""";

    static String statements(String table) {
        if (!Set.of("current", "history", "history_long").contains(table))
            throw new IllegalArgumentException();
        return """
SELECT e.THREAD_ID AS threadId, t.PROCESSLIST_ID AS sessionId, e.EVENT_ID AS eventId,
  e.END_EVENT_ID AS endEventId, e.SQL_TEXT AS sqlText, e.DIGEST AS digest,
  e.DIGEST_TEXT AS digestText, e.CURRENT_SCHEMA AS schemaName,
  e.TIMER_START AS timerStart, e.TIMER_END AS timerEnd,
  e.TIMER_WAIT/1000000000000 AS seconds, e.LOCK_TIME/1000000000000 AS lockSeconds,
  e.ROWS_EXAMINED AS rowsExamined, e.ROWS_AFFECTED AS rowsAffected,
  e.ROWS_SENT AS rowsSent, e.MYSQL_ERRNO AS mysqlError,
  OCTET_LENGTH(e.SQL_TEXT)>=@@performance_schema_max_sql_text_length AS truncated,
  e.EVENT_NAME AS eventName
FROM performance_schema.events_statements_%s e
LEFT JOIN performance_schema.threads t ON t.THREAD_ID=e.THREAD_ID
WHERE e.SQL_TEXT IS NOT NULL AND (t.PROCESSLIST_ID IS NULL OR t.PROCESSLIST_ID<>CONNECTION_ID())
ORDER BY e.TIMER_START DESC LIMIT %d
"""
                .formatted(table, MAX_EVIDENCE_ROWS);
    }

    static final String DIGESTS =
            """
SELECT DIGEST AS digest, DIGEST_TEXT AS sqlPattern, COUNT_STAR AS executionCount,
  SUM_ROWS_EXAMINED AS totalRowsExamined, AVG_TIMER_WAIT/1000000000000 AS averageSeconds
FROM performance_schema.events_statements_summary_by_digest
WHERE DIGEST IS NOT NULL ORDER BY SUM_TIMER_WAIT DESC LIMIT %d
"""
                    .formatted(MAX_DIGEST_ROWS);
    static final String INDEXES =
            """
            SELECT TABLE_SCHEMA AS schemaName, TABLE_NAME AS tableName, INDEX_NAME AS indexName,
              NON_UNIQUE AS nonUnique, SEQ_IN_INDEX AS columnOrder, COLUMN_NAME AS columnName,
              COLLATION AS direction, CARDINALITY AS cardinality, IS_VISIBLE AS visible
            FROM information_schema.statistics WHERE TABLE_SCHEMA=? AND TABLE_NAME=?
            ORDER BY INDEX_NAME, SEQ_IN_INDEX
            """;
}
