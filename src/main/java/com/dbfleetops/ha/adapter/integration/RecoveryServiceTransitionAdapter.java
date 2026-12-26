package com.dbfleetops.ha.adapter.integration;

import com.dbfleetops.ha.application.PitrTransitionService;
import com.dbfleetops.recovery.RecoveryRun;
import com.dbfleetops.recovery.application.required.RecoveryServiceTransitions;

import org.springframework.stereotype.Component;

/** 복구의 전환 요청을 HA 실행 경로에 연결하고 영속 엔티티를 복구 경계의 조회 결과로 변환합니다. */
@Component
public class RecoveryServiceTransitionAdapter implements RecoveryServiceTransitions {
    private final PitrTransitionService transitions;

    public RecoveryServiceTransitionAdapter(PitrTransitionService transitions) {
        this.transitions = transitions;
    }

    @Override
    public void captureApproval(RecoveryRun recovery) {
        transitions.captureApproval(recovery);
    }

    @Override
    public Transition request(RecoveryRun recovery, Acceptance acceptance) {
        var run =
                transitions.request(
                        recovery,
                        acceptance == null
                                ? null
                                : new PitrTransitionService.Acceptance(
                                        acceptance.requestId(),
                                        acceptance.excludedData(),
                                        acceptance.reprocessing()));
        return new Transition(
                run.getId(),
                run.getClusterId(),
                run.getJobId(),
                run.getRecoveryRunId(),
                run.isExcludedDataAccepted(),
                run.isReprocessingAccepted(),
                run.getRecoveryApprovalJson(),
                run.getIntent() == null ? null : run.getIntent().name(),
                run.getSourceInstanceId(),
                run.getSourceUuid(),
                run.getTargetInstanceId(),
                run.getTargetUuid(),
                run.getTopologyVersion(),
                run.getPolicyVersion(),
                run.getState(),
                run.isMutationStarted(),
                run.isServiceRestored(),
                run.getProtectionState(),
                run.getProtectionBackupJobId(),
                run.getProtectionRestoredAt(),
                run.getProtectionReason(),
                run.getCreatedAt(),
                run.getServiceRestoredAt(),
                run.getReason(),
                run.getEvidenceJson(),
                run.getStrategy().name(),
                run.isDataLossAccepted(),
                run.isDataLossPossible());
    }
}
