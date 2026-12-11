package com.dbfleetops.health.port;

import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.health.domain.ConnectionSummary;
import com.dbfleetops.health.domain.DatabaseUptimeInfo;
import com.dbfleetops.health.domain.DatabaseVersionInfo;
import com.dbfleetops.health.domain.LockWaitInfo;
import com.dbfleetops.health.domain.LongTransactionInfo;
import com.dbfleetops.health.domain.SessionInfo;
import com.dbfleetops.health.domain.SlowQueryInfo;

import java.util.List;

/** 대상 DB의 읽기 전용 진단을 엔진별 구현에 위임하는 경계입니다. */
public interface DatabaseDiagnosticPort {

    /** 이 구현이 진단할 수 있는 DB 엔진을 반환합니다. */
    DatabaseEngine supports();

    /** 대상 DB에 연결하여 서버 버전을 읽습니다. 조회 실패는 예외로 전달합니다. */
    DatabaseVersionInfo getVersion(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** 대상 서버가 시작된 후 경과한 시간을 초 단위로 읽습니다. */
    DatabaseUptimeInfo getUptime(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** 현재 연결 수와 서버의 연결 한도 정보를 읽습니다. */
    ConnectionSummary getConnectionSummary(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** 관측 시점의 세션 목록을 읽습니다. 세션을 종료하지 않습니다. */
    List<SessionInfo> getSessions(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** 구현의 장기 실행 기준에 해당하는 트랜잭션을 읽습니다. */
    List<LongTransactionInfo> getLongTransactions(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** 현재 잠금 대기 세션과 차단 세션의 관계를 읽습니다. */
    List<LockWaitInfo> getLockWaits(
            ManagedDatabase database,
            DatabaseCredential credential
    );

    /** SQL 패턴별 누적 통계에서 느린 쿼리 정보를 읽습니다. 개별 실행 이력은 아닙니다. */
    List<SlowQueryInfo> getSlowQueries(
            ManagedDatabase database,
            DatabaseCredential credential
    );
}
