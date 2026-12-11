package com.dbfleetops.database.api;

import com.dbfleetops.database.application.DatabaseInventoryService;
import com.dbfleetops.database.dto.DatabaseCreateRequest;
import com.dbfleetops.database.dto.DatabaseResponse;
import com.dbfleetops.database.dto.DatabaseUpdateRequest;
import com.dbfleetops.database.dto.ConnectBusinessVerificationProfileRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/database-instances")
public class DatabaseInventoryController {

    private final DatabaseInventoryService databaseInventoryService;

    public DatabaseInventoryController(DatabaseInventoryService databaseInventoryService) {
        this.databaseInventoryService = databaseInventoryService;
    }

    /** 대상 DB 접속을 검증한 뒤 관리 정보와 암호화된 접속 자격 증명을 등록합니다. */
    @PostMapping
    public DatabaseResponse create(@RequestBody DatabaseCreateRequest request) {
        return databaseInventoryService.create(request);
    }

    /** 등록된 DB 관리 정보 목록을 조회합니다. 접속 비밀번호는 응답에 포함하지 않습니다. */
    @GetMapping
    public List<DatabaseResponse> findAll() {
        return databaseInventoryService.findAll();
    }

    /** DB ID에 해당하는 관리 정보와 연결된 Agent 및 검증 프로필 정보를 조회합니다. */
    @GetMapping("/{databaseId}")
    public DatabaseResponse findById(@PathVariable Long databaseId) {
        return databaseInventoryService.findById(databaseId);
    }

    /** 새 접속 정보로 연결을 검증한 뒤 DB 관리 정보와 자격 증명을 갱신합니다. */
    @PatchMapping("/{databaseId}")
    public DatabaseResponse update(
            @PathVariable Long databaseId,
            @RequestBody DatabaseUpdateRequest request
    ) {
        return databaseInventoryService.update(databaseId, request);
    }

    /** 관리 대상을 비활성화합니다. 실제 DB나 저장된 관리 이력을 삭제하지 않습니다. */
    @DeleteMapping("/{databaseId}")
    public void deactivate(@PathVariable Long databaseId) {
        databaseInventoryService.deactivate(databaseId);
    }

    /** 이 DB의 백업 복원 검증에 사용할 업무 규칙 프로필 연결을 변경합니다. */
    @PutMapping("/{databaseId}/business-verification-profile")
    public DatabaseResponse connectBusinessVerificationProfile(@PathVariable Long databaseId,
            @RequestBody ConnectBusinessVerificationProfileRequest request) {
        return databaseInventoryService.connectBusinessVerificationProfile(databaseId,
                request.profileKey());
    }
}
