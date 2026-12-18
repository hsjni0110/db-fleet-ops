package com.dbfleetops.ha.domain;

import static com.dbfleetops.ha.domain.FailureAssessment.State.*;
import static com.dbfleetops.ha.domain.ObservationWindow.Path.*;

import java.time.Instant;

/** 장애 분류는 전환 허가가 아니다. 최종 GTID와 실제 차단은 실행 단계에서 별도로 확인한다. */
public class FailoverPolicy {
    public FailureAssessment evaluate(ObservationWindow window, HAPolicy policy, Instant now) {
        var service = window.state(SERVICE, now, policy.freshness());
        var direct = window.state(DIRECT, now, policy.freshness());
        var management = window.state(MANAGEMENT, now, policy.freshness());
        var paths = java.util.List.of(service, direct, management);
        FailureAssessment.State state;
        String reason;
        if (paths.stream().anyMatch(path -> !path.known())) {
            state = UNKNOWN;
            reason = "관측 누락·만료 또는 대상 불일치 · 자동 전환 금지";
        } else if (paths.stream()
                .allMatch(path -> path.successes() >= policy.recoveryThreshold())) {
            state = HEALTHY;
            reason = "모든 경로 정상화 확인";
        } else if (service.failures() >= policy.failureThreshold()
                && direct.successes() > 0
                && management.successes() > 0) {
            state = ROUTING_FAILURE;
            reason = "서비스 접속 경로 장애 · DB 승격 대상 아님";
        } else if (service.failures() >= policy.failureThreshold()
                && direct.failures() >= policy.failureThreshold()) {
            state = CONFIRMED;
            reason = "데이터 경로 연속 장애 · 안전 전환 조건 확인 필요";
        } else {
            state = SUSPECT;
            reason = "장애 또는 정상화 연속 횟수 미충족";
        }
        var ids = paths.stream().flatMap(path -> path.probeIds().stream()).toList();
        return new FailureAssessment(
                state,
                reason,
                ids,
                window.topologyVersion(),
                state == CONFIRMED && policy.enabled());
    }
}
