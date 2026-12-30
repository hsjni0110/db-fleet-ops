package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.ReadScalingService;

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
}
