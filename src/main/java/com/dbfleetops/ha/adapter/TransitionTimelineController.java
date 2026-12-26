package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.TransitionTimelineService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 전환의 저장된 관측 근거를 읽기 전용으로 제공합니다. */
@RestController
@RequestMapping("/api/clusters/{clusterId}/transitions")
public class TransitionTimelineController {
    private final TransitionTimelineService timelines;

    public TransitionTimelineController(TransitionTimelineService timelines) {
        this.timelines = timelines;
    }

    @GetMapping("/{transitionId}/timeline")
    public TransitionTimelineService.Timeline get(
            @PathVariable String clusterId, @PathVariable String transitionId) {
        return timelines.get(clusterId, transitionId);
    }
}
