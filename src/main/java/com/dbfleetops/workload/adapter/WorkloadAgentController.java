package com.dbfleetops.workload.adapter;

import com.dbfleetops.workload.application.WorkloadAgentService;
import com.dbfleetops.workload.application.WorkloadService;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Agent 토큰은 URL이 아닌 요청 본문으로 전달합니다. */
@RestController
@RequestMapping("/internal/v1/agents/{agentId}/workloads")
public class WorkloadAgentController {
    private final WorkloadAgentService service;

    public WorkloadAgentController(WorkloadAgentService service) {
        this.service = service;
    }

    public record Token(String agentToken) {}

    @PostMapping("/commands")
    public List<WorkloadAgentService.Command> commands(
            @PathVariable Long agentId, @RequestBody Token token) {
        return service.commands(agentId, token.agentToken());
    }

    @PostMapping("/{id}/reports")
    public WorkloadService.View report(
            @PathVariable Long agentId,
            @PathVariable String id,
            @RequestBody WorkloadAgentService.Report report) {
        return service.report(agentId, id, report);
    }
}
