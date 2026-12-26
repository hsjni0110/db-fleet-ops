package com.dbfleetops.recovery.application.required;

import com.dbfleetops.recovery.RecoveryRun;

import java.time.Instant;

/** 복구가 요구하는 서비스 전환 경계입니다. 구현체가 전환 저장과 실행 Job 연결을 책임집니다. */
public interface RecoveryServiceTransitions {
    /** 복구 승인에 현재 클러스터 ID와 토폴로지 버전을 기록합니다. 관리 대상 클러스터가 하나로 확정되지 않으면 자동 전환에 사용할 수 없는 승인으로 기록합니다. */
    void captureApproval(RecoveryRun recovery);

    /**
     * 복구와 클러스터의 쓰기 잠금 아래 10분 이내 승인과 현재 후보·토폴로지를 검증하고 전환 Job을 등록합니다. 같은 요청 ID의 재시도는 기존 전환을 반환하며, 이미
     * 서비스가 복원된 동일 후보의 요청도 재사용합니다. 승인 충돌은 HTTP 409, 유효하지 않은 요청 UUID는 HTTP 400으로 전달합니다.
     */
    Transition request(RecoveryRun recovery, Acceptance acceptance);

    /** 전환 요청 UUID와 제외 데이터·재처리 영향에 대한 운영자의 명시적 동의입니다. 두 동의 모두 필요합니다. */
    record Acceptance(String requestId, boolean excludedData, boolean reprocessing) {}

    /**
     * 전환 요청의 불변 조회 결과입니다. 기존 전환 HTTP 응답의 Job, 승인 근거, 실행 상태와 보호 복원 정보를 모두 보존합니다. intent와 상태 문자열은 전환
     * 실행기가 사용하는 기존 공개 값을 그대로 전달합니다.
     */
    record Transition(
            String id,
            String clusterId,
            Long jobId,
            Long recoveryRunId,
            boolean excludedDataAccepted,
            boolean reprocessingAccepted,
            String recoveryApprovalJson,
            String intent,
            String sourceInstanceId,
            String sourceUuid,
            String targetInstanceId,
            String targetUuid,
            long topologyVersion,
            long policyVersion,
            String state,
            boolean mutationStarted,
            boolean serviceRestored,
            String protectionState,
            Long protectionBackupJobId,
            Instant protectionRestoredAt,
            String protectionReason,
            Instant createdAt,
            Instant serviceRestoredAt,
            String reason,
            String evidenceJson,
            String strategy,
            boolean dataLossAccepted,
            boolean dataLossPossible) {
        public Transition(
                String id,
                String clusterId,
                Long jobId,
                Long recoveryRunId,
                boolean excludedDataAccepted,
                boolean reprocessingAccepted,
                String recoveryApprovalJson,
                String intent,
                String sourceInstanceId,
                String sourceUuid,
                String targetInstanceId,
                String targetUuid,
                long topologyVersion,
                long policyVersion,
                String state,
                boolean mutationStarted,
                boolean serviceRestored,
                String protectionState,
                Long protectionBackupJobId,
                Instant protectionRestoredAt,
                String protectionReason,
                Instant createdAt,
                Instant serviceRestoredAt,
                String reason,
                String evidenceJson) {
            this(
                    id,
                    clusterId,
                    jobId,
                    recoveryRunId,
                    excludedDataAccepted,
                    reprocessingAccepted,
                    recoveryApprovalJson,
                    intent,
                    sourceInstanceId,
                    sourceUuid,
                    targetInstanceId,
                    targetUuid,
                    topologyVersion,
                    policyVersion,
                    state,
                    mutationStarted,
                    serviceRestored,
                    protectionState,
                    protectionBackupJobId,
                    protectionRestoredAt,
                    protectionReason,
                    createdAt,
                    serviceRestoredAt,
                    reason,
                    evidenceJson,
                    "LOSSLESS",
                    false,
                    false);
        }
    }
}
