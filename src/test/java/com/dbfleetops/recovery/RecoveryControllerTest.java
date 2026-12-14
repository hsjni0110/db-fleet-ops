package com.dbfleetops.recovery;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dbfleetops.common.error.GlobalExceptionHandler;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RecoveryControllerTest {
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
