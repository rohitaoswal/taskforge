package com.taskforge.api.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.taskforge.api.support.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ApiRequestLimitsIntegrationTest extends PostgresTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rejectsOversizedBodyWithTheStandardErrorEnvelope() throws Exception {
        String oversized = "x".repeat(1024 * 1024 + 1);

        mockMvc.perform(
                        post("/api/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"email\":\"" + oversized + "\",\"password\":\"secret\"}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.status").value(413))
                .andExpect(jsonPath("$.code").value("REQUEST_BODY_TOO_LARGE"))
                .andExpect(jsonPath("$.path").value("/api/auth/login"));
    }

    @Test
    void rejectsOversizedHeaderWithTheStandardErrorEnvelope() throws Exception {
        mockMvc.perform(
                        post("/api/auth/login")
                                .header("X-Large", "x".repeat(4097))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"email\":\"nobody@example.com\",\"password\":\"secret\"}"))
                .andExpect(status().isRequestHeaderFieldsTooLarge())
                .andExpect(jsonPath("$.status").value(431))
                .andExpect(jsonPath("$.code").value("REQUEST_HEADERS_TOO_LARGE"))
                .andExpect(jsonPath("$.path").value("/api/auth/login"));
    }
}
