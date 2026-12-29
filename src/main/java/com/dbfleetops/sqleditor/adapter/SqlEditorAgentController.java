package com.dbfleetops.sqleditor.adapter;

import com.dbfleetops.sqleditor.application.SqlEditorAgentService;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Agent 토큰과 SQL은 URL·접근 로그에 남지 않도록 요청 본문으로만 전달합니다. */
@RestController
@RequestMapping("/internal/v1/agents/{agentId}/sql-editor")
public class SqlEditorAgentController {
    private final SqlEditorAgentService service;

    public SqlEditorAgentController(SqlEditorAgentService service) {
        this.service = service;
    }

    /** SQL과 결과를 브라우저·중간 캐시에 남기지 않습니다. */
    @ModelAttribute
    public void preventCaching(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    public record Token(String agentToken) {}

    @PostMapping("/commands")
    public List<SqlEditorAgentService.Command> commands(
            @PathVariable Long agentId, @RequestBody Token token) {
        return service.commands(agentId, token.agentToken());
    }

    @PostMapping("/{id}/reports")
    public void report(
            @PathVariable Long agentId,
            @PathVariable String id,
            @RequestBody SqlEditorAgentService.Report report) {
        service.report(agentId, id, report);
    }
}
