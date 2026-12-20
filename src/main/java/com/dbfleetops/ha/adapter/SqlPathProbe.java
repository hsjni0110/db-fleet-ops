package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.HAObservationService.Target;
import com.dbfleetops.ha.domain.ObservationWindow;

import org.springframework.stereotype.Component;

import java.sql.DriverManager;
import java.util.Properties;

@Component
public class SqlPathProbe {
    public record Result(String serverUuid, boolean healthy) {}

    public Result probe(Target target, ObservationWindow.Path path) {
        String host =
                path == ObservationWindow.Path.SERVICE
                        ? "fleetops-proxy-" + target.clusterId()
                        : "fleetops-db-" + target.instanceId();
        int timeout = Math.toIntExact(target.policy().sqlTimeout().toMillis());
        var properties = new Properties();
        properties.setProperty("user", target.username());
        properties.setProperty("password", target.password());
        properties.setProperty("connectTimeout", Integer.toString(timeout));
        properties.setProperty("socketTimeout", Integer.toString(timeout));
        properties.setProperty("allowPublicKeyRetrieval", "true");
        properties.setProperty("useSSL", "false");
        long started = System.nanoTime();
        try (var connection =
                DriverManager.getConnection("jdbc:mysql://" + host + ":3306/", properties)) {
            long remaining = timeout - (System.nanoTime() - started) / 1_000_000;
            if (remaining <= 0) return new Result(target.serverUuid(), false);
            connection.setNetworkTimeout(Runnable::run, (int) remaining);
            try (var query = connection.createStatement();
                    var rows =
                            query.executeQuery(
                                    "SELECT @@server_uuid, @@global.read_only,"
                                            + " @@global.super_read_only")) {
                if (!rows.next()) return new Result(target.serverUuid(), false);
                return new Result(rows.getString(1), !rows.getBoolean(2) && !rows.getBoolean(3));
            }
        } catch (Exception failed) {
            // SQL 예외 문자열에는 접속·인증 정보가 포함될 수 있어 저장하지 않는다.
            return new Result(target.serverUuid(), false);
        }
    }
}
