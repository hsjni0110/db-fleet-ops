package com.dbfleetops.sqleditor.adapter;

import com.dbfleetops.sqleditor.application.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 운영자 접근키를 확인한 뒤 대상 조회와 단일 SQL 실행을 제공합니다. */
@RestController
@RequestMapping("/api/sql-editor")
public class SqlEditorController {
    private final SqlEditorAccess access;
    private final SqlEditorService service;

    public SqlEditorController(SqlEditorAccess access, SqlEditorService service) {
        this.access = access;
        this.service = service;
    }

    /** SQL과 결과를 브라우저·중간 캐시에 남기지 않습니다. */
    @ModelAttribute
    public void preventCaching(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/targets")
    public List<SqlEditorService.Target> targets(
            @RequestHeader(value = "X-SQL-Editor-Key", required = false) String key) {
        access.require(key);
        return service.targets();
    }

    @PostMapping("/executions")
    public SqlEditorService.View execute(
            @RequestHeader(value = "X-SQL-Editor-Key", required = false) String key,
            @RequestBody SqlEditorService.Request request) {
        access.require(key);
        return service.execute(request);
    }

    @GetMapping("/executions/{id}")
    public SqlEditorService.View get(
            @RequestHeader(value = "X-SQL-Editor-Key", required = false) String key,
            @PathVariable String id) {
        access.require(key);
        return service.get(id);
    }
}
