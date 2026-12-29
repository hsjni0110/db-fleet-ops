package com.dbfleetops.workload.adapter;

import com.dbfleetops.workload.application.WorkloadService;
import com.dbfleetops.workload.domain.WorkloadRun.Kind;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 스키마 조회·미리보기는 비동기 읽기 작업이며 실제 INSERT는 start에서만 요청합니다. */
@RestController
@RequestMapping("/api/workloads")
public class WorkloadController {
    private final WorkloadService service;

    public WorkloadController(WorkloadService service) {
        this.service = service;
    }

    @GetMapping
    public List<WorkloadService.View> list(@RequestParam(required = false) String clusterId) {
        return service.list(clusterId);
    }

    @GetMapping("/{id}")
    public WorkloadService.View get(@PathVariable String id) {
        return service.get(id);
    }

    @PostMapping("/inspect")
    public WorkloadService.View inspect(@RequestBody WorkloadService.Request request) {
        return service.prepare(Kind.INSPECT, request);
    }

    @PostMapping("/preview")
    public WorkloadService.View preview(@RequestBody WorkloadService.Request request) {
        return service.prepare(Kind.PREVIEW, request);
    }

    @PostMapping("/start")
    public WorkloadService.View start(@RequestBody WorkloadService.Start request) {
        return service.start(request);
    }

    @PostMapping("/{id}/stop")
    public WorkloadService.View stop(@PathVariable String id) {
        return service.stop(id);
    }
}
