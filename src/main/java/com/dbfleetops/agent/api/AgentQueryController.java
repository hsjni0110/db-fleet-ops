package com.dbfleetops.agent.api;

import com.dbfleetops.agent.application.AgentQueryService;
import com.dbfleetops.agent.dto.AgentConsoleResponse;
import com.dbfleetops.agent.dto.AgentDetailResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/agents")
public class AgentQueryController {

    private final AgentQueryService agentQueryService;

    public AgentQueryController(AgentQueryService agentQueryService) {
        this.agentQueryService = agentQueryService;
    }

    /** 등록된 Agent 목록과 마지막 Heartbeat를 기준으로 계산한 표시 상태를 조회합니다. */
    @GetMapping
    public List<AgentConsoleResponse> findAll() {
        return agentQueryService.findAll();
    }

    /** Agent 상세 정보와 수집된 호스트 지표를 조회합니다. */
    @GetMapping("/{agentId}")
    public AgentDetailResponse findById(@PathVariable Long agentId) {
        return agentQueryService.findById(agentId);
    }
}
