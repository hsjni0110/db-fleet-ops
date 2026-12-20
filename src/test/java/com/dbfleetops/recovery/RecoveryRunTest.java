package com.dbfleetops.recovery;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class RecoveryRunTest {
    @Test
    void approvalExpiresAfterTenMinutesAndReverificationInvalidatesIt() {
        var run = run();
        run.start();
        run.verifying();
        run.complete(run.getCandidateId(), "v1", checks("10002"));
        run.approve();
        var expires = run.getApprovalExpiresAt();
        assertThat(expires).isEqualTo(run.getApprovedAt().plusSeconds(600));
        assertThat(run.hasCurrentApproval(expires.minusNanos(1))).isTrue();
        assertThat(run.hasCurrentApproval(expires)).isFalse();
        run.reverify();
        assertThat(run.hasCurrentApproval(expires.minusSeconds(60))).isFalse();
        assertThat(run.getApprovalExpiresAt()).isNull();
    }

    @Test
    void releasedArtifactCannotBeReusedForAnotherRecovery() {
        var run = run();
        run.releaseArtifacts();
        assertThatThrownBy(run::start).isInstanceOf(IllegalStateException.class);
    }

    private RecoveryRun run() {
        return new RecoveryRun(
                3L,
                "RESUME_SERVICE",
                "{}",
                Map.of(
                        "technical",
                        "통과",
                        "business",
                        "0",
                        "request:101",
                        "10001",
                        "request:102",
                        "10002"));
    }

    private List<RecoveryRun.Check> checks(String recipient102) {
        return List.of(
                new RecoveryRun.Check("technical", "필수 테이블", "통과", null),
                new RecoveryRun.Check("business", "기본 업무 규칙", "0", null),
                new RecoveryRun.Check("request:101", "요청 101", "10001", null),
                new RecoveryRun.Check("request:102", "요청 102", recipient102, null));
    }

    @Test
    void missingPreservedRequestBlocksApprovalAndRequiresRebuild() {
        var run = run();
        run.start();
        run.verifying();
        run.complete(run.getCandidateId(), "v1", checks("없음"));
        assertThat(run.getStatus()).isEqualTo("DATA_FAILED");
        assertThat(run.getSummary()).contains("102");
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(run::reverify).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void restoreSuccessAloneNeverAuthorizesUse() {
        var run = run();
        run.start();
        run.verifying();
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
        run.complete(run.getCandidateId(), "v1", List.of());
        assertThat(run.getStatus()).isEqualTo("CHECK_ERROR");
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void permissionErrorCanBeRecheckedWithoutReplaying() {
        var run = run();
        run.start();
        var candidate = run.getCandidateId();
        run.verifying();
        run.complete(
                candidate,
                "v1",
                List.of(new RecoveryRun.Check("technical", "필수 테이블", null, "권한 확인 필요")));
        run.reverify();
        assertThat(run.getCandidateId()).isEqualTo(candidate);
        run.complete(candidate, "v1", checks("10002"));
        run.approve();
        assertThat(run.getStatus()).isEqualTo("APPROVED");
    }

    @Test
    void retryUsesFreshCandidateAndDiscardsPriorApproval() {
        var run = run();
        run.start();
        var old = run.getCandidateId();
        run.verifying();
        run.complete(old, "v1", checks("10002"));
        run.approve();
        run.rebuild();
        assertThat(run.getCandidateId()).isNotEqualTo(old);
        assertThat(run.getStatus()).isEqualTo("RESTORING");
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
        run.verifying();
        assertThatThrownBy(() -> run.complete(old, "v1", checks("10002")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void duplicateExecutionCannotReplayIntoSameCandidate() {
        var run = run();
        run.start();
        assertThatThrownBy(run::start).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(run::rebuild).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failedDataTakesPriorityOverCheckError() {
        var run = run();
        run.start();
        run.verifying();
        run.complete(
                run.getCandidateId(),
                "v1",
                List.of(new RecoveryRun.Check("request:102", "요청 102", "없음", null)));
        assertThat(run.getStatus()).isEqualTo("DATA_FAILED");
    }

    @Test
    void approvalPendingBlocksUseAndChangedFingerprintInvalidates() {
        var run = run();
        run.start();
        run.verifying();
        run.complete(run.getCandidateId(), "v1", checks("10002"));
        run.beginApproval();
        assertThat(run.running()).isTrue();
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
        run.finishApproval(run.getCandidateId(), "v2", checks("10002"));
        assertThat(run.getStatus()).isEqualTo("STALE");
    }

    @Test
    void ruleExecutionErrorKeepsSuccessfulTechnicalChecks() {
        var run =
                new RecoveryRun(
                        1L, "INSPECT", "{}", Map.of("technical", "통과", "rule:custom:id", "0"));
        run.start();
        run.verifying();
        run.complete(
                run.getCandidateId(),
                "hash",
                List.of(
                        new RecoveryRun.Check("technical", "테이블 무결성", "통과", null),
                        new RecoveryRun.Check("rule:custom:id", "금액 검사", null, "컬럼 확인 필요")));
        assertThat(run.getStatus()).isEqualTo("CHECK_ERROR");
        assertThat(run.getSummary()).contains("금액 검사", "컬럼 확인 필요");
        assertThat(run.getResults()).hasSize(2);
    }
}
