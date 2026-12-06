package com.dbfleetops.recovery;

import com.dbfleetops.common.config.CorsConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.hamcrest.Matchers.containsString;

@WebMvcTest(RecoveryRuleController.class)
@Import(CorsConfig.class)
class RecoveryRuleControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean RecoveryRules rules;
    @Test void consoleCanPreflightRuleSave() throws Exception {
        mvc.perform(options("/api/v1/database-instances/1/recovery-rules")
                .header("Origin","http://localhost:5173").header("Access-Control-Request-Method","PUT")
                .header("Access-Control-Request-Headers","content-type"))
            .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin","http://localhost:5173"))
            .andExpect(header().string("Access-Control-Allow-Methods",containsString("PUT")));
    }
}
