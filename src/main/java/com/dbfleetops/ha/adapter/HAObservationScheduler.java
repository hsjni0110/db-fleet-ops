package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.HAObservationService;
import com.dbfleetops.ha.domain.ObservationWindow;

import jakarta.annotation.PreDestroy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.*;

@Component
public class HAObservationScheduler {
    private static final int MAX_CONCURRENT_PROBES = 4;
    private final HAObservationService observations;
    private final SqlPathProbe sql;
    private final ThreadPoolExecutor probes =
            new ThreadPoolExecutor(
                    MAX_CONCURRENT_PROBES,
                    MAX_CONCURRENT_PROBES,
                    0,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    new ThreadPoolExecutor.AbortPolicy());

    public HAObservationScheduler(HAObservationService observations, SqlPathProbe sql) {
        this.observations = observations;
        this.sql = sql;
    }

    @Scheduled(fixedDelay = 500)
    public void observe() {
        for (var target : observations.targets()) {
            for (var path :
                    List.of(ObservationWindow.Path.SERVICE, ObservationWindow.Path.DIRECT)) {
                var probe = observations.issue(target, path);
                if (probe == null) continue;
                try {
                    probes.execute(
                            () -> {
                                var result = sql.probe(target, path);
                                observations.report(
                                        target, probe, result.serverUuid(), result.healthy());
                            });
                } catch (RejectedExecutionException busy) {
                    // 관측 자원이 부족하면 보고 누락으로 남긴다. DB 장애로 바꾸지 않는다.
                }
            }
        }
    }

    @PreDestroy
    public void close() {
        probes.shutdownNow();
    }
}
