package com.dbfleetops.operation.workflow.application.service;

import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;

import java.util.List;
import java.util.Objects;

/** 외부 상태를 변경하지 않고 소유권·충돌·예약 가능 여부를 판정합니다. */
public class OperationGuard {
    /** 실행 대상·관측 버전·중복 요청 식별자와 이번 작업이 추가로 예약할 자원을 전달합니다. */
    public record OperationIntent(
            OperationKind kind,
            String hostId,
            String targetId,
            String expectedVersion,
            String requestId,
            ResourceRequirements resourceRequest) {}

    /** 판정 시점의 소유권·관측 신선도·진행 작업·예산과 기존 예약량입니다. */
    public record ResourceSnapshot(
            boolean owned,
            String hostId,
            String version,
            boolean fresh,
            List<OperationKind> activeOperations,
            ResourceRequirements budget,
            ResourceRequirements reservations) {}

    /** 실행 허용 여부와 운영자에게 표시할 판단 근거입니다. 실행 완료를 의미하지 않습니다. */
    public record OperationDecision(boolean allowed, String reason) {}

    /**
     * 관측·진단은 변경 작업과 독립적으로 허용하고, 변경 작업은 소유권·관측 버전·충돌·예산을 검사합니다. 자원을 예약하거나 잠그지 않으므로 호출자가 판정과 예약 사이의
     * 동시성을 제어해야 합니다.
     */
    public OperationDecision evaluate(OperationIntent intent, ResourceSnapshot state) {
        Objects.requireNonNull(intent);
        Objects.requireNonNull(state);
        if (intent.kind() == null
                || intent.targetId() == null
                || intent.requestId() == null
                || intent.requestId().isBlank()
                || intent.resourceRequest() == null) return blocked("명령 식별 정보가 없습니다.");
        if (intent.kind() == OperationKind.OBSERVE || intent.kind() == OperationKind.DIAGNOSE)
            return new OperationDecision(true, "독립된 관측 실행");
        if (!Objects.equals(intent.hostId(), state.hostId()) || intent.hostId() == null)
            return blocked("다른 호스트의 자원입니다.");
        if (!state.fresh()
                || intent.expectedVersion() == null
                || !intent.expectedVersion().equals(state.version()))
            return blocked("관측 또는 명령 버전이 오래되었습니다.");
        if (!state.owned()
                && (intent.kind() == OperationKind.RETIRE
                        || intent.kind() == OperationKind.TRANSITION))
            return blocked("외부 등록 자원의 파괴·전환은 허용하지 않습니다.");
        for (OperationKind active : state.activeOperations()) {
            if (active == OperationKind.OBSERVE || active == OperationKind.DIAGNOSE) continue;
            // 부하 생성은 서비스 트래픽이므로 HA 전환을 막지 않습니다. 자원 회수 작업과는 충돌합니다.
            if (active == OperationKind.WORKLOAD && intent.kind() != OperationKind.RETIRE) continue;
            if (active == OperationKind.UNKNOWN
                    || active == OperationKind.RETIRE
                    || intent.kind() == OperationKind.RETIRE
                    || (active == OperationKind.RESTORE && intent.kind() == OperationKind.RESTORE)
                    || active == OperationKind.TRANSITION
                    || intent.kind() == OperationKind.TRANSITION
                    || (active == OperationKind.CONFIGURE
                            && intent.kind() == OperationKind.CONFIGURE)
                    || (active == OperationKind.SEED
                            && (intent.kind() == OperationKind.CONFIGURE
                                    || intent.kind() == OperationKind.SEED))
                    || (active == OperationKind.CONFIGURE && intent.kind() == OperationKind.SEED))
                return blocked("충돌 작업의 실제 종료 확인이 필요합니다: " + active);
        }
        if (!intent.resourceRequest().fits(state.budget(), state.reservations()))
            return blocked("호스트 CPU·메모리·디스크 예약 예산이 부족합니다.");
        return new OperationDecision(true, "실행 조건 충족");
    }

    private OperationDecision blocked(String reason) {
        return new OperationDecision(false, reason);
    }
}
