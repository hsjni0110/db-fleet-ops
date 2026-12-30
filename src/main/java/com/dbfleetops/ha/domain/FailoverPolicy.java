package com.dbfleetops.ha.domain;

import static com.dbfleetops.ha.domain.FailureAssessment.State.*;
import static com.dbfleetops.ha.domain.ObservationWindow.Path.*;

import java.time.Instant;

/** 장애 분류는 전환 허가가 아니다. 최종 GTID와 실제 차단은 실행 단계에서 별도로 확인한다. */
public class FailoverPolicy {
    public FailureAssessment evaluate(ObservationWindow window, HAPolicy policy, Instant now) {
        var paths =
                new java.util.EnumMap<ObservationWindow.Path, ObservationWindow.PathState>(
                        ObservationWindow.Path.class);
        for (var path : ObservationWindow.Path.values())
            paths.put(path, window.state(path, now, policy.freshness()));
        return evaluate(paths, window.topologyVersion(), policy);
    }

    /** 공유 관측도 로컬 관측과 동일한 장애 판정 규칙을 적용한다. */
    public FailureAssessment evaluate(
            java.util.Map<ObservationWindow.Path, ObservationWindow.PathState> states,
            long topologyVersion,
            HAPolicy policy) {
        var unknown = new ObservationWindow.PathState(false, 0, 0, java.util.List.of());
        var service = states.getOrDefault(SERVICE, unknown);
        var direct = states.getOrDefault(DIRECT, unknown);
        var management = states.getOrDefault(MANAGEMENT, unknown);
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
                state, reason, ids, topologyVersion, state == CONFIRMED && policy.enabled());
    }
}
