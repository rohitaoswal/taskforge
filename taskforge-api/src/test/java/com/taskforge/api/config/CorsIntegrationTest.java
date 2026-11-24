package com.taskforge.api.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.taskforge.api.support.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class CorsIntegrationTest extends PostgresTestSupport {

    @DynamicPropertySource
    static void registerCorsProperties(DynamicPropertyRegistry registry) {
        registry.add(
                "taskforge.cors.allowed-origins",
                () -> "http://localhost:5173,https://frontend.example.test");
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    void allowedPreflightSucceedsWithoutATokenAndExposesOnlyTheConfiguredHeaders() throws Exception {
        mockMvc.perform(
                        options("/api/jobs")
                                .header("Origin", "http://localhost:5173")
                                .header("Access-Control-Request-Method", "GET")
                                .header("Access-Control-Request-Headers", "Authorization, Content-Type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"))
                .andExpect(header().string("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
    }

    @Test
    void disallowedOriginDoesNotReceiveCorsHeaders() throws Exception {
        mockMvc.perform(
                        options("/api/jobs")
                                .header("Origin", "https://evil.example.test")
                                .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void preflightIsOpenButARealProtectedRequestStillNeedsAToken() throws Exception {
        mockMvc.perform(
                        options("/api/jobs")
                                .header("Origin", "https://frontend.example.test")
                                .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(
                        header().string(
                                        "Access-Control-Allow-Origin",
                                        "https://frontend.example.test"));

        mockMvc.perform(get("/api/jobs").header("Origin", "https://frontend.example.test"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
