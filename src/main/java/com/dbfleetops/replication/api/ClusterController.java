package com.dbfleetops.replication.api;

import com.dbfleetops.replication.application.ClusterService;
import com.dbfleetops.replication.application.ReplicaService;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/clusters")
public class ClusterController {
    private final ClusterService clusters;
    private final ReplicaService replicas;

    public ClusterController(ClusterService clusters, ReplicaService replicas) {
        this.clusters = clusters;
        this.replicas = replicas;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ClusterService.View create(@RequestBody ClusterService.Create request) {
        return clusters.create(request);
    }

    @GetMapping
    public List<ClusterService.View> list() {
        return clusters.list();
    }

    @GetMapping("/{id}")
    public ClusterService.View get(@PathVariable String id) {
        return clusters.get(id);
    }

    @PostMapping("/{id}/replicas")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ReplicaService.View createReplica(
            @PathVariable String id, @RequestBody ReplicaService.Create request) {
        return replicas.create(id, request);
    }

    @GetMapping("/{id}/replicas")
    public List<ReplicaService.View> replicas(@PathVariable String id) {
        return replicas.list(id);
    }

    /** Proxy 전용 상태 확인: 비밀·자산 정보 없이 HTTP 상태만 반환한다. */
    @GetMapping("/replicas/{instanceId}/readiness")
    public org.springframework.http.ResponseEntity<Void> readiness(
            @PathVariable String instanceId) {
        return org.springframework.http.ResponseEntity.status(
                        replicas.readyForReadCheck(instanceId)
                                ? HttpStatus.OK
                                : HttpStatus.SERVICE_UNAVAILABLE)
                .build();
    }

    @PostMapping("/{id}/replicas/{instanceId}/retire")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ReplicaService.View retire(
            @PathVariable String id,
            @PathVariable String instanceId,
            @RequestBody ReplicaService.Retire request) {
        return replicas.retire(id, instanceId, request);
    }
}
