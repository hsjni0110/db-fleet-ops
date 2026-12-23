package com.dbfleetops.ha.adapter.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.dbfleetops.ha.application.PitrTransitionService;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.recovery.RecoveryRun;
import com.dbfleetops.recovery.application.required.RecoveryServiceTransitions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class RecoveryServiceTransitionAdapterTest {
    private final PitrTransitionService transitions = mock(PitrTransitionService.class);
    private final RecoveryServiceTransitionAdapter adapter =
            new RecoveryServiceTransitionAdapter(transitions);
    private final RecoveryRun recovery = mock(RecoveryRun.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test
    void responsePreservesEveryEntityJsonFieldAcrossTransitionStates() {
        var acceptance = new RecoveryServiceTransitions.Acceptance("request", true, false);
        var run =
                new TransitionRun(
                        "request",
                        "cluster",
                        7L,
                        TransitionGate.Intent.PITR_CUTOVER,
                        "source",
                        "source-uuid",
                        "target",
                        "target-uuid",
                        3L,
                        4L);
        run.bindRecovery(9L, true, false, "{\"approval\":true}");
        when(transitions.request(
                        recovery, new PitrTransitionService.Acceptance("request", true, false)))
                .thenReturn(run);

        assertWireParity(run, acceptance);
        run.beginMutation();
        run.attachProtectionBackup(11L);
        run.restored("{\"verified\":true}");
        assertWireParity(run, acceptance);
        run.protectionRestored();
        assertWireParity(run, acceptance);
        run.requireInspection("inspection", "{\"failed\":true}");
        assertWireParity(run, acceptance);
    }

    private void assertWireParity(
            TransitionRun run, RecoveryServiceTransitions.Acceptance acceptance) {
        JsonNode actual = json.valueToTree(adapter.request(recovery, acceptance));
        assertThat(actual).isEqualTo(json.valueToTree(run));
    }

    @Test
    void approvalCaptureDelegatesTheSameManagedRecovery() {
        adapter.captureApproval(recovery);
        verify(transitions).captureApproval(recovery);
    }

    @Test
    void absentAcceptancePreservesExistingConflict() {
        var conflict = new ResponseStatusException(HttpStatus.CONFLICT, "명시적 동의 필요");
        when(transitions.request(recovery, null)).thenThrow(conflict);
        assertThatThrownBy(() -> adapter.request(recovery, null)).isSameAs(conflict);
    }
}
