package com.dbfleetops.recovery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** HTTP 상태 조회와 독립적으로 저장된 복구 상태를 갱신합니다. */
@Component
@Profile("!worker")
public class RecoverySynchronizationScheduler {
    private static final int BATCH_SIZE = 100;
    private static final Logger log =
            LoggerFactory.getLogger(RecoverySynchronizationScheduler.class);
    private final RecoveryRunRepository runs;
    private final RecoveryWorkRepository works;
    private final RecoveryService service;

    public RecoverySynchronizationScheduler(
            RecoveryRunRepository runs, RecoveryWorkRepository works, RecoveryService service) {
        this.runs = runs;
        this.works = works;
        this.service = service;
    }

    /** 준비 작업과 아직 무효화되지 않은 복구 작업을 각각 별도 트랜잭션으로 갱신합니다. 갱신 실패는 다음 주기에 재시도합니다. */
    @Scheduled(fixedDelayString = "${db-fleetops.recovery.synchronization-interval-ms:5000}")
    public void synchronize() {
        synchronizePreparations();
        synchronizeRuns();
    }

    private void synchronizePreparations() {
        long afterId = 0;
        while (true) {
            var preparationIds =
                    works.findPendingPreparationIds(afterId, PageRequest.of(0, BATCH_SIZE));
            if (preparationIds.isEmpty()) return;
            for (Long preparationId : preparationIds) {
                try {
                    service.synchronizePreparation(preparationId);
                } catch (RuntimeException failure) {
                    log.warn(
                            "Recovery preparation {} synchronization failed",
                            preparationId,
                            failure);
                }
            }
            afterId = preparationIds.getLast();
        }
    }

    private void synchronizeRuns() {
        long afterId = 0;
        while (true) {
            var runIds = runs.findSynchronizationIds(afterId, PageRequest.of(0, BATCH_SIZE));
            if (runIds.isEmpty()) return;
            for (Long runId : runIds) {
                try {
                    service.synchronizeRun(runId);
                } catch (RuntimeException failure) {
                    log.warn("Recovery run {} synchronization failed", runId, failure);
                }
            }
            afterId = runIds.getLast();
        }
    }
}
