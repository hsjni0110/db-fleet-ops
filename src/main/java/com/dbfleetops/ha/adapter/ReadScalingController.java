package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.ReadScalingService;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/clusters/{id}")
public class ReadScalingController {
    private final ReadScalingService service;

    public ReadScalingController(ReadScalingService service) {
        this.service = service;
    }

    @GetMapping("/read-scaling")
    public ReadScalingService.View get(@PathVariable String id) {
        return service.view(id);
    }

    @PutMapping("/read-scaling")
    public ReadScalingService.View configure(
            @PathVariable String id, @RequestBody ReadScalingService.Configure request) {
        return service.configure(id, request);
    }

    @PostMapping("/read-metrics")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void report(
            @PathVariable String id,
            @RequestHeader(value = "X-Read-Metrics-Token", required = false) String token,
            @RequestBody ReadScalingService.Report report) {
        service.report(id, token, report);
    }
}
