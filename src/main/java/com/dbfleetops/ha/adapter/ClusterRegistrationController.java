package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.FailoverCoordinator;
import com.dbfleetops.ha.domain.HAPolicy;
import com.dbfleetops.replication.application.ClusterService;
import com.dbfleetops.topology.domain.DatabaseCluster;

import jakarta.persistence.EntityManager;

import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** 클러스터와 초기 HA 정책은 하나의 트랜잭션으로 등록합니다. */
@RestController
public class ClusterRegistrationController {
    private final ClusterService clusters;
    private final FailoverCoordinator coordinator;
    private final EntityManager em;

    public ClusterRegistrationController(
            ClusterService clusters, FailoverCoordinator coordinator, EntityManager em) {
        this.clusters = clusters;
        this.coordinator = coordinator;
        this.em = em;
    }

    public record Create(
            String requestId,
            String primaryInstanceId,
            String readCredentialRef,
            int minimumReplicas,
            int maximumReplicas,
            HAController.Configure haPolicy) {}

    /** 생성 전에 원자적 정책 등록 지원 여부를 확인하는 읽기 전용 계약입니다. */
    public record Capabilities(java.util.List<String> strategies, boolean atomicClusterPolicy) {}

    @GetMapping("/api/ha-capabilities")
    public Capabilities capabilities() {
        return new Capabilities(java.util.List.of("LOSSLESS", "BEST_EFFORT"), true);
    }

    @PostMapping("/api/clusters")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public ClusterService.View create(@RequestBody Create request) {
        HAPolicy initial;
        try {
            initial =
                    request.haPolicy() == null
                            ? HAPolicy.defaults(false)
                            : request.haPolicy().apply(HAPolicy.defaults(false));
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
        boolean existed = em.find(DatabaseCluster.class, request.requestId()) != null;
        var view =
                clusters.create(
                        new ClusterService.Create(
                                request.requestId(),
                                request.primaryInstanceId(),
                                request.readCredentialRef(),
                                request.minimumReplicas(),
                                request.maximumReplicas()));
        if (!existed
                && em.find(com.dbfleetops.ha.domain.HAConfiguration.class, view.clusterId())
                        == null) coordinator.configure(view.clusterId(), initial);
        else if (request.haPolicy() != null) {
            var current = coordinator.policy(view.clusterId());
            var comparable =
                    new HAPolicy(
                            initial.enabled(),
                            initial.interval(),
                            initial.sqlTimeout(),
                            initial.freshness(),
                            initial.failureThreshold(),
                            initial.recoveryThreshold(),
                            current.version(),
                            initial.strategy(),
                            initial.dataLossAccepted());
            if (!current.equals(comparable))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "같은 요청 ID의 초기 정책 변경 불가");
        }
        return view;
    }
}
