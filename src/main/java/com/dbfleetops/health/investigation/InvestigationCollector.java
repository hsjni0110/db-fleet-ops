package com.dbfleetops.health.investigation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.slf4j.LoggerFactory;

@Component
public class InvestigationCollector {
    private final InvestigationService service;
    private final String databaseIds;
    public InvestigationCollector(InvestigationService service, @Value("${db-fleetops.investigation.database-ids:}") String databaseIds) { this.service=service; this.databaseIds=databaseIds; }
    @Scheduled(fixedDelayString="${db-fleetops.investigation.interval-ms:30000}")
    public void collect() {
        for(String id:databaseIds.split(",")) {
            if(id.isBlank()) continue;
            try { service.capture(Long.valueOf(id.trim())); }
            catch(Exception e) { LoggerFactory.getLogger(getClass()).warn("Diagnostic capture failed for DB {}: {}",id,e.getClass().getSimpleName()); }
        }
    }
}
