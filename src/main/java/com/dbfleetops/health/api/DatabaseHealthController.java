package com.dbfleetops.health.api;

import com.dbfleetops.health.application.DatabaseHealthService;
import com.dbfleetops.health.domain.DatabaseHealth;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
public class DatabaseHealthController {

    private final DatabaseHealthService databaseHealthService;

    public DatabaseHealthController(
            DatabaseHealthService databaseHealthService
    ) {
        this.databaseHealthService = databaseHealthService;
    }

    /** 서버 설정의 기본 대상 DB에 접속을 시도하고 연결 상태와 응답 시간을 반환합니다. */
    @GetMapping("/api/v1/databases/default/health")
    public ResponseEntity<DatabaseHealthResponse> getHealth() {
        DatabaseHealth health =
                databaseHealthService.checkDefaultDatabase();

        DatabaseHealthResponse response =
                DatabaseHealthResponse.from(health);

        return ResponseEntity.ok(response);
    }

    /** 등록된 대상 DB의 연결 상태를 점검하고 결과를 저장합니다. 접속 실패도 점검 결과로 반환합니다. */
    @PostMapping("/api/v1/database-instances/{databaseId}/health-checks")
    public ResponseEntity<com.dbfleetops.health.dto.DatabaseHealthResponse> checkDatabaseInstance(
            @PathVariable Long databaseId
    ) {
        com.dbfleetops.health.dto.DatabaseHealthResponse response =
                databaseHealthService.check(databaseId);

        return ResponseEntity.ok(response);
    }
}