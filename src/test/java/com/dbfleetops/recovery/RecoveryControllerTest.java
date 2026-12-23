package com.dbfleetops.recovery;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dbfleetops.common.error.GlobalExceptionHandler;
import com.dbfleetops.recovery.application.required.RecoveryServiceTransitions;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RecoveryControllerTest {
    @Test
    void switchPreservesAcceptanceFieldsAndAcceptedResponse() throws Exception {
        var service = mock(RecoveryService.class);
        var acceptance =
                new RecoveryServiceTransitions.Acceptance(
                        "ce2caa9b-6f58-45ce-a66e-73410437af2a", true, false);
        var transition =
                new RecoveryServiceTransitions.Transition(
                        acceptance.requestId(),
                        "cluster",
                        7L,
                        2L,
                        true,
                        false,
                        "{}",
                        "PITR_CUTOVER",
                        "source",
                        "source-uuid",
                        "target",
                        "target-uuid",
                        3L,
                        4L,
                        "REQUESTED",
                        false,
                        false,
                        "PENDING",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
        when(service.switchService(3L, 2L, acceptance)).thenReturn(transition);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new RecoveryController(
                                        service, mock(RecoveryArtifactReferences.class)))
                        .build();

        mvc.perform(
                        post("/api/v1/database-instances/3/recoveries/2/switch")
                                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"requestId":"ce2caa9b-6f58-45ce-a66e-73410437af2a",
                                         "excludedData":true,"reprocessing":false}
                                        """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("jobId").value(7))
                .andExpect(jsonPath("recoveryRunId").value(2))
                .andExpect(jsonPath("excludedDataAccepted").value(true))
                .andExpect(jsonPath("reprocessingAccepted").value(false))
                .andExpect(jsonPath("serviceRestored").value(false))
                .andExpect(jsonPath("intent").value("PITR_CUTOVER"));
        verify(service).switchService(3L, 2L, acceptance);
    }

    @Test
    void invalidRetryExplainsNextActionInsteadOfGenericInternalError() throws Exception {
        var service = mock(RecoveryService.class);
        when(service.reverify(3L, 2L))
                .thenThrow(new IllegalStateException("데이터 오류는 계획을 수정한 뒤 다시 복구해야 합니다."));
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new RecoveryController(
                                        service,
                                        org.mockito.Mockito.mock(RecoveryArtifactReferences.class)))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .build();
        mvc.perform(post("/api/v1/database-instances/3/recoveries/2/reverify"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("detail").value("데이터 오류는 계획을 수정한 뒤 다시 복구해야 합니다."));
    }
}
