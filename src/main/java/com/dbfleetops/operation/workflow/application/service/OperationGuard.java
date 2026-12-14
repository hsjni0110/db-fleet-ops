package com.dbfleetops.operation.workflow.application.service;

import java.util.List;
import java.util.Objects;

/** 외부 상태를 변경하지 않고 소유권·충돌·예약 가능 여부를 판정합니다. */
public class OperationGuard {
    public enum Kind {
        OBSERVE,
        DIAGNOSE,
        BACKUP,
        RESTORE,
        SEED,
        TRANSITION,
        CONFIGURE,
        RETIRE,
        UNKNOWN
    }

    public record Resources(double cpu, long memoryBytes, long storageBytes) {
        public static final Resources NONE = new Resources(0, 0, 0);

        public Resources {
            if (!Double.isFinite(cpu) || cpu < 0 || memoryBytes < 0 || storageBytes < 0)
                throw new IllegalArgumentException("자원 요청은 유한한 0 이상이어야 합니다.");
        }

        public boolean fits(Resources budget, Resources reserved) {
            return cpu <= budget.cpu - reserved.cpu
                    && memoryBytes <= budget.memoryBytes - reserved.memoryBytes
                    && storageBytes <= budget.storageBytes - reserved.storageBytes;
        }
    }

    public record OperationIntent(
            Kind kind,
            String hostId,
            String targetId,
            String expectedVersion,
            String requestId,
            Resources resourceRequest) {}

    public record ResourceSnapshot(
            boolean owned,
            String hostId,
            String version,
            boolean fresh,
            List<Kind> activeOperations,
            Resources budget,
            Resources reservations) {}

    public record OperationDecision(boolean allowed, String reason) {}

    public OperationDecision evaluate(OperationIntent intent, ResourceSnapshot state) {
        Objects.requireNonNull(intent);
        Objects.requireNonNull(state);
        if (intent.kind() == null
                || intent.targetId() == null
                || intent.requestId() == null
                || intent.requestId().isBlank()
                || intent.resourceRequest() == null) return blocked("명령 식별 정보가 없습니다.");
        if (intent.kind() == Kind.OBSERVE || intent.kind() == Kind.DIAGNOSE)
            return new OperationDecision(true, "독립된 관측 실행");
        if (!Objects.equals(intent.hostId(), state.hostId()) || intent.hostId() == null)
            return blocked("다른 호스트의 자원입니다.");
        if (!state.fresh()
                || intent.expectedVersion() == null
                || !intent.expectedVersion().equals(state.version()))
            return blocked("관측 또는 명령 버전이 오래되었습니다.");
        if (!state.owned() && (intent.kind() == Kind.RETIRE || intent.kind() == Kind.TRANSITION))
            return blocked("외부 등록 자원의 파괴·전환은 허용하지 않습니다.");
        for (Kind active : state.activeOperations()) {
            if (active == Kind.OBSERVE || active == Kind.DIAGNOSE) continue;
            if (active == Kind.UNKNOWN
                    || active == Kind.RETIRE
                    || intent.kind() == Kind.RETIRE
                    || (active == Kind.RESTORE && intent.kind() == Kind.RESTORE)
                    || active == Kind.TRANSITION
                    || intent.kind() == Kind.TRANSITION
                    || (active == Kind.CONFIGURE && intent.kind() == Kind.CONFIGURE)
                    || (active == Kind.SEED
                            && (intent.kind() == Kind.CONFIGURE || intent.kind() == Kind.SEED))
                    || (active == Kind.CONFIGURE && intent.kind() == Kind.SEED))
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
