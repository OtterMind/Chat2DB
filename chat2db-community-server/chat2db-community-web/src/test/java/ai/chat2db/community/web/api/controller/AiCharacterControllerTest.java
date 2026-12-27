package ai.chat2db.community.web.api.controller;

import ai.chat2db.community.domain.api.service.ai.IAiCharacterService;
import ai.chat2db.community.web.api.config.exception.EasyControllerExceptionHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class AiCharacterControllerTest {
    private MockMvc controller(IAiCharacterService service) {
        return MockMvcBuilders.standaloneSetup(new AiCharacterController(service))
                .setControllerAdvice(new EasyControllerExceptionHandler())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{\"text\":[]}", "{}", "{\"text\":null}", "{\"text\":\"\"}",
            "{\"text\":\" \\t\\n\"}"})
    void rejectsMissingOrBlankTextBeforeCallingService(String body) throws Exception {
        MockMvc mvc = controller(text -> fail("Invalid text reached the service"));
        mvc.perform(post("/api/character/handler").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("common.paramError"));
    }

    @Test
    void passesNonBlankTextUnchangedAndReturnsTheExtractedSql() throws Exception {
        MockMvc mvc = controller(text -> {
            assertEquals("  ```sql\nSELECT 1;\n```  ", text);
            return "SELECT 1;";
        });
        mvc.perform(post("/api/character/handler").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"  ```sql\\nSELECT 1;\\n```  \"}"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").value("SELECT 1;"));
    }
}
