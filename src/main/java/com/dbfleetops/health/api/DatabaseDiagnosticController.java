package com.dbfleetops.health.api;

import com.dbfleetops.health.application.DatabaseDiagnosticService;
import com.dbfleetops.health.dto.ConnectionSummaryResponse;
import com.dbfleetops.health.dto.DatabaseUptimeResponse;
import com.dbfleetops.health.dto.DatabaseVersionResponse;
import com.dbfleetops.health.dto.LockWaitResponse;
import com.dbfleetops.health.dto.LongTransactionResponse;
import com.dbfleetops.health.dto.SessionResponse;
import com.dbfleetops.health.dto.SlowQueryResponse;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/diagnostics")
public class DatabaseDiagnosticController {

    private final DatabaseDiagnosticService diagnosticService;

    public DatabaseDiagnosticController(
            DatabaseDiagnosticService diagnosticService
    ) {
        this.diagnosticService = diagnosticService;
    }

    /** 등록된 접속 정보로 대상 DB에 연결하여 현재 서버 버전을 조회합니다. */
    @GetMapping("/version")
    public ResponseEntity<DatabaseVersionResponse> getVersion(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getVersion(databaseId)
        );
    }

    /** 대상 DB의 현재 가동 시간을 조회합니다. 단위는 응답의 uptimeSeconds를 따릅니다. */
    @GetMapping("/uptime")
    public ResponseEntity<DatabaseUptimeResponse> getUptime(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getUptime(databaseId)
        );
    }

    /** 대상 DB에서 현재 연결 수와 연결 한도 정보를 조회합니다. */
    @GetMapping("/connections")
    public ResponseEntity<ConnectionSummaryResponse> getConnectionSummary(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getConnectionSummary(databaseId)
        );
    }

    /** 대상 DB에서 관측 시점의 세션 목록을 조회합니다. 과거 이력 조회가 아닙니다. */
    @GetMapping("/sessions")
    public ResponseEntity<List<SessionResponse>> getSessions(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getSessions(databaseId)
        );
    }

    /** 대상 DB에서 장기 실행 트랜잭션을 조회합니다. 트랜잭션을 종료하지 않습니다. */
    @GetMapping("/long-transactions")
    public ResponseEntity<List<LongTransactionResponse>> getLongTransactions(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getLongTransactions(databaseId)
        );
    }

    /** 대상 DB에서 현재 잠금 대기와 차단 세션 관계를 조회합니다. 잠금을 해제하지 않습니다. */
    @GetMapping("/lock-waits")
    public ResponseEntity<List<LockWaitResponse>> getLockWaits(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getLockWaits(databaseId)
        );
    }

    /** Performance Schema의 SQL 패턴별 누적 실행 통계를 조회합니다. 개별 요청의 실행 이력과 구분합니다. */
    @GetMapping("/slow-queries")
    public ResponseEntity<List<SlowQueryResponse>> getSlowQueries(
            @PathVariable Long databaseId
    ) {
        return ResponseEntity.ok(
                diagnosticService.getSlowQueries(databaseId)
        );
    }
}