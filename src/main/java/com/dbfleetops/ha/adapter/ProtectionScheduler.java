package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.ProtectionRebinder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "db-fleetops.worker", name = "enabled", havingValue = "true")
public class ProtectionScheduler {
    private static final Logger log = LoggerFactory.getLogger(ProtectionScheduler.class);
    private final ProtectionRebinder protection;

    public ProtectionScheduler(ProtectionRebinder protection) {
        this.protection = protection;
    }

    @Scheduled(fixedDelayString = "${db-fleetops.ha-protection.poll-ms:2000}")
    public void tick() {
        for (String id : protection.pending()) {
            try {
                protection.tick(id);
            } catch (RuntimeException failure) {
                log.warn("후속 보호 요청 미완료 transitionId={}", id);
            }
        }
    }
}
