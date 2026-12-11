package com.dbfleetops.health.port;

import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.health.domain.HealthStatus;

/** 등록된 DB와 자격 증명으로 연결 상태를 점검하는 엔진별 경계입니다. */
public interface DatabaseHealthCheckPort {

    /** 이 구현이 점검할 수 있는 DB 엔진을 반환합니다. */
    DatabaseEngine supports();

    /** 대상 DB의 접속을 시도하여 성공 여부, 상태와 밀리초 단위 응답 시간을 반환합니다. */
    HealthCheckResult check(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    record HealthCheckResult(
            HealthStatus status,
            boolean connectionSuccess,
            long responseTimeMs,
            String message
    ) {
    }
}
