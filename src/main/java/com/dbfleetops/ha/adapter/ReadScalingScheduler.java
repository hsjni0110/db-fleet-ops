package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.ReadScalingService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Agent 관측을 주기적으로 판단하며 한 클러스터의 실패를 다른 클러스터로 전파하지 않는다. */
@Component
@ConditionalOnProperty(prefix = "db-fleetops.worker", name = "enabled", havingValue = "true")
public class ReadScalingScheduler {
    private static final Logger log = LoggerFactory.getLogger(ReadScalingScheduler.class);
    private final ReadScalingService scaling;

    public ReadScalingScheduler(ReadScalingService scaling) {
        this.scaling = scaling;
    }

    @Scheduled(fixedDelayString = "${db-fleetops.read-scaling.poll-ms:5000}")
    public void tick() {
        for (String id : scaling.clusterIds()) {
            try {
                scaling.tick(id);
            } catch (RuntimeException error) {
                log.warn("Replica 자동 확장 판단 실패 clusterId={}", id, error);
            }
        }
    }
}
