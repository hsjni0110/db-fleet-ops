package com.dbfleetops.backup.application;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="db-fleetops.worker",name="enabled",havingValue="true")
public class BackupPolicyScheduler {
    private final BackupPolicyService policies;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(BackupPolicyScheduler.class);
    public BackupPolicyScheduler(BackupPolicyService policies) {this.policies=policies;}
    @Scheduled(fixedDelayString="${db-fleetops.backup-policy.poll-ms:10000}")
    public void tick() {
        for(Long id:policies.due()) {
            try {policies.tick(id);} catch(RuntimeException failure) {log.warn("backup_policy_tick_failed databaseId={}",id);}
        }
    }
}
