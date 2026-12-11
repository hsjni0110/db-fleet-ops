package com.dbfleetops.policy.api;

import com.dbfleetops.policy.application.ConfigurationApplyQueryService;
import com.dbfleetops.policy.dto.ConfigurationApplyResponse;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class ConfigurationApplyController {

    private final ConfigurationApplyQueryService applyQueryService;

    public ConfigurationApplyController(ConfigurationApplyQueryService applyQueryService) {
        this.applyQueryService = applyQueryService;
    }

    /** 저장된 설정 적용 결과와 항목별 변경 전후 값을 조회합니다. */
    @GetMapping("/configuration-applies/{applyId}")
    public ConfigurationApplyResponse getApply(@PathVariable Long applyId) {
        return applyQueryService.getApply(applyId);
    }

    /** 운영 Job에 연결된 설정 적용 결과를 조회합니다. */
    @GetMapping("/jobs/{jobId}/configuration-apply")
    public ConfigurationApplyResponse getApplyByJobId(@PathVariable Long jobId) {
        return applyQueryService.getApplyByJobId(jobId);
    }
}
