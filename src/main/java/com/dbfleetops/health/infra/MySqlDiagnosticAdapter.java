package com.dbfleetops.health.infra;

import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.health.domain.ConnectionSummary;
import com.dbfleetops.health.domain.DatabaseUptimeInfo;
import com.dbfleetops.health.domain.DatabaseVersionInfo;
import com.dbfleetops.health.domain.LockWaitInfo;
import com.dbfleetops.health.domain.LongTransactionInfo;
import com.dbfleetops.health.domain.SessionInfo;
import com.dbfleetops.health.domain.SlowQueryInfo;
import com.dbfleetops.health.port.DatabaseDiagnosticPort;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

@Component
public class MySqlDiagnosticAdapter implements DatabaseDiagnosticPort {
    private final CredentialCipher credentialCipher;

    public MySqlDiagnosticAdapter(CredentialCipher credentialCipher) {
        this.credentialCipher = credentialCipher;
    }

    @Override
    public DatabaseEngine supports() {
        return DatabaseEngine.MYSQL;
    }

    @Override
    public DatabaseVersionInfo getVersion(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SELECT VERSION()")
        ) {
            if (resultSet.next()) {
                return new DatabaseVersionInfo(
                        resultSet.getString(1)
                );
            }

            throw new IllegalStateException("MySQL version result is empty.");
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL version.",
                    e
            );
        }
    }

    @Override
    public DatabaseUptimeInfo getUptime(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SHOW GLOBAL STATUS LIKE 'Uptime'"
                )
        ) {
            if (resultSet.next()) {
                return new DatabaseUptimeInfo(
                        Long.parseLong(resultSet.getString("Value"))
                );
            }

            throw new IllegalStateException("MySQL uptime result is empty.");
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL uptime.",
                    e
            );
        }
    }

    @Override
    public ConnectionSummary getConnectionSummary(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement()
        ) {
            int currentConnections = getStatusValue(
                    statement,
                    "Threads_connected"
            );
    
            int runningConnections = getStatusValue(
                    statement,
                    "Threads_running"
            );
    
            int maxConnections = getVariableValue(
                    statement,
                    "max_connections"
            );
    
            double usagePercent =
                    calculateUsagePercent(
                            currentConnections,
                            maxConnections
                    );
    
            return new ConnectionSummary(
                    currentConnections,
                    runningConnections,
                    maxConnections,
                    usagePercent
            );
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL connection summary.",
                    e
            );
        }
    }

    private int getStatusValue(
        Statement statement,
        String name
    ) throws Exception {
        try (
                ResultSet resultSet = statement.executeQuery(
                        "SHOW GLOBAL STATUS LIKE '" + name + "'"
                )
        ) {
            if (resultSet.next()) {
                return Integer.parseInt(
                        resultSet.getString("Value")
                );
            }

            throw new IllegalStateException(
                    "MySQL status value not found. name=" + name
            );
        }
    }

    private int getVariableValue(
            Statement statement,
            String name
    ) throws Exception {
        try (
                ResultSet resultSet = statement.executeQuery(
                        "SHOW GLOBAL VARIABLES LIKE '" + name + "'"
                )
        ) {
            if (resultSet.next()) {
                return Integer.parseInt(
                        resultSet.getString("Value")
                );
            }

            throw new IllegalStateException(
                    "MySQL variable value not found. name=" + name
            );
        }
    }

    private double calculateUsagePercent(
            int currentConnections,
            int maxConnections
    ) {
        if (maxConnections <= 0) {
            return 0.0;
        }

        return Math.round(
                ((double) currentConnections / maxConnections * 100.0) * 100.0
        ) / 100.0;
    }

    @Override
    public List<SessionInfo> getSessions(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        String sql = """
                SELECT
                    ID,
                    USER,
                    HOST,
                    DB,
                    COMMAND,
                    TIME,
                    STATE,
                    INFO
                FROM information_schema.PROCESSLIST
                ORDER BY TIME DESC
                """;

        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)
        ) {
            List<SessionInfo> sessions =
                    new java.util.ArrayList<>();

            while (resultSet.next()) {
                sessions.add(
                        new SessionInfo(
                                resultSet.getLong("ID"),
                                resultSet.getString("USER"),
                                resultSet.getString("HOST"),
                                resultSet.getString("DB"),
                                resultSet.getString("COMMAND"),
                                resultSet.getLong("TIME"),
                                resultSet.getString("STATE"),
                                preview(
                                        resultSet.getString("INFO")
                                )
                        )
                );
            }

            return sessions;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL sessions.",
                    e
            );
        }
    }

    private String preview(
        String value
    ) {
        if (value == null || value.isBlank()) {
            return null;
        }

        String normalized =
                value.replaceAll("\\s+", " ").trim();

        int maxLength = 300;

        if (normalized.length() <= maxLength) {
            return normalized;
        }

        return normalized.substring(0, maxLength);
    }

    @Override
    public List<LongTransactionInfo> getLongTransactions(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        String sql = """
                SELECT
                    trx_id,
                    trx_state,
                    trx_started,
                    TIMESTAMPDIFF(SECOND, trx_started, NOW()) AS duration_seconds,
                    trx_mysql_thread_id,
                    trx_query
                FROM information_schema.innodb_trx
                WHERE TIMESTAMPDIFF(SECOND, trx_started, NOW()) >= 30
                ORDER BY trx_started ASC
                """;

        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)
        ) {
            List<LongTransactionInfo> transactions =
                    new java.util.ArrayList<>();

            while (resultSet.next()) {
                transactions.add(
                        new LongTransactionInfo(
                                resultSet.getString("trx_id"),
                                resultSet.getString("trx_state"),
                                resultSet.getTimestamp("trx_started")
                                        .toLocalDateTime(),
                                resultSet.getLong("duration_seconds"),
                                resultSet.getLong("trx_mysql_thread_id"),
                                preview(resultSet.getString("trx_query"))
                        )
                );
            }

            return transactions;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL long transactions.",
                    e
            );
        }
    }

    @Override
    public List<LockWaitInfo> getLockWaits(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        String sql = """
                SELECT
                    lock_waits.requesting_engine_transaction_id AS waiting_trx_id,
                    waiting_thread.processlist_id AS waiting_thread_id,
                    waiting_thread.processlist_info AS waiting_query,
                    lock_waits.blocking_engine_transaction_id AS blocking_trx_id,
                    blocking_thread.processlist_id AS blocking_thread_id,
                    blocking_thread.processlist_info AS blocking_query
                FROM performance_schema.data_lock_waits lock_waits
                JOIN performance_schema.threads waiting_thread
                    ON lock_waits.requesting_thread_id = waiting_thread.thread_id
                JOIN performance_schema.threads blocking_thread
                    ON lock_waits.blocking_thread_id = blocking_thread.thread_id
                WHERE lock_waits.engine = 'INNODB'
                    AND waiting_thread.processlist_id IS NOT NULL
                    AND blocking_thread.processlist_id IS NOT NULL
                """;

        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)
        ) {
            List<LockWaitInfo> lockWaits =
                    new java.util.ArrayList<>();

            while (resultSet.next()) {
                lockWaits.add(
                        new LockWaitInfo(
                                resultSet.getString("waiting_trx_id"),
                                resultSet.getLong("waiting_thread_id"),
                                preview(resultSet.getString("waiting_query")),
                                resultSet.getString("blocking_trx_id"),
                                resultSet.getLong("blocking_thread_id"),
                                preview(resultSet.getString("blocking_query"))
                        )
                );
            }

            return lockWaits;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(
                    "Failed to get MySQL lock waits.",
                    e
            );
        }
    }

    @Override
    public List<SlowQueryInfo> getSlowQueries(
            ManagedDatabase database,
            DatabaseCredential credential
    ) {
        String sql = """
                SELECT
                    DIGEST_TEXT,
                    COUNT_STAR,
                    ROUND(AVG_TIMER_WAIT / 1000000000000, 6) AS avg_seconds,
                    ROUND(MAX_TIMER_WAIT / 1000000000000, 6) AS max_seconds,
                    SUM_ROWS_EXAMINED,
                    SUM_ROWS_SENT
                FROM performance_schema.events_statements_summary_by_digest
                WHERE DIGEST_TEXT IS NOT NULL
                ORDER BY AVG_TIMER_WAIT DESC
                LIMIT 10
                """;

        try (
                Connection connection = getConnection(database, credential);
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)
        ) {
            List<SlowQueryInfo> slowQueries =
                    new java.util.ArrayList<>();

            while (resultSet.next()) {
                slowQueries.add(
                        new SlowQueryInfo(
                                preview(resultSet.getString("DIGEST_TEXT")),
                                resultSet.getLong("COUNT_STAR"),
                                resultSet.getDouble("avg_seconds"),
                                resultSet.getDouble("max_seconds"),
                                resultSet.getLong("SUM_ROWS_EXAMINED"),
                                resultSet.getLong("SUM_ROWS_SENT")
                        )
                );
            }

            return slowQueries;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to get MySQL slow queries.",
                    e
            );
        }
    }

    private Connection getConnection(
            ManagedDatabase database,
            DatabaseCredential credential
    ) throws java.sql.SQLException {
        String jdbcUrl = "jdbc:mysql://"
                + database.getHost()
                + ":"
                + database.getPort()
                + "/"
                + database.getDatabaseName()
                + "?connectTimeout=3000&socketTimeout=3000";

        return DriverManager.getConnection(
                jdbcUrl,
                credential.getUsername(),
                credential.revealPassword(credentialCipher)
        );
    }
}
