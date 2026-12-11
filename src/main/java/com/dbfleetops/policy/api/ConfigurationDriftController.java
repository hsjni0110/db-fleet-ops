package com.dbfleetops.policy.api;

import com.dbfleetops.policy.application.ConfigurationDriftService;
import com.dbfleetops.policy.dto.ConfigurationDriftResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class ConfigurationDriftController {

    private final ConfigurationDriftService driftService;

    public ConfigurationDriftController(ConfigurationDriftService driftService) {
        this.driftService = driftService;
    }

    /** DB에 저장된 가장 최근 설정 차이 점검 결과를 조회합니다. 새 점검을 실행하지 않습니다. */
    @GetMapping("/database-instances/{databaseId}/configuration-drifts/latest")
    public ConfigurationDriftResponse getLatestDrift(@PathVariable Long databaseId) {
        return driftService.getLatestDrift(databaseId);
    }

    /** DB의 저장된 설정 차이 점검 이력을 조회합니다. */
    @GetMapping("/database-instances/{databaseId}/configuration-drifts")
    public List<ConfigurationDriftResponse> getDriftsByDatabaseId(@PathVariable Long databaseId) {
        return driftService.getDriftsByDatabaseId(databaseId);
    }

    /** 점검 ID에 해당하는 설정 차이와 항목별 비교 결과를 조회합니다. */
    @GetMapping("/configuration-drifts/{driftId}")
    public ConfigurationDriftResponse getDrift(@PathVariable Long driftId) {
        return driftService.getDrift(driftId);
    }
}
