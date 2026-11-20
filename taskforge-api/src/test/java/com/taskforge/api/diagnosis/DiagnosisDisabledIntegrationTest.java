package com.taskforge.api.diagnosis;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.diagnosis.model.DiagnosisModel;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestHostResolverConfig.class)
class DiagnosisDisabledIntegrationTest extends PostgresTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ApplicationContext applicationContext;

    @BeforeEach
    void clearDatabase() {
        cleanup();
    }

    @AfterEach
    void cleanUpAfterTest() {
        cleanup();
    }

    @Test
    void aiIsDisabledByDefaultAndNoModelBeanExists() throws Exception {
        assertTrue(applicationContext.getBeansOfType(DiagnosisModel.class).isEmpty());
        AuthSession session = registerAndLogin("disabled-ai@example.com");
        UUID jobId = createManualJob(session.token());
        UUID runId = insertDeadRun(jobId, session.userId());

        mockMvc.perform(
                        post("/api/runs/{id}/diagnosis", runId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_DIAGNOSIS_DISABLED"))
                .andExpect(jsonPath("$.message").value("AI diagnosis is not enabled"));

        mockMvc.perform(
                        get("/api/runs/{id}/diagnosis", runId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_DIAGNOSIS_DISABLED"));

        mockMvc.perform(post("/api/runs/{id}/diagnosis", runId))
                .andExpect(status().isUnauthorized());
    }

    private AuthSession registerAndLogin(String email) throws Exception {
        String password = "CorrectHorseBatteryStaple1";
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andExpect(status().isCreated());
        MvcResult login =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"email\":\"%s\",\"password\":\"%s\"}"
                                                        .formatted(email, password)))
                        .andExpect(status().isOk())
                        .andReturn();
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.token");
        UUID userId =
                jdbc.queryForObject(
                        "SELECT id FROM app_user WHERE username = ?", UUID.class, email);
        return new AuthSession(token, userId);
    }

    private UUID createManualJob(String token) throws Exception {
        MvcResult result =
                mockMvc.perform(
                                post("/api/jobs")
                                        .header("Authorization", bearer(token))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {
                                                  "name": "disabled-ai-job",
                                                  "jobType": "HTTP",
                                                  "params": {"url": "http://example.com/hook"},
                                                  "scheduleKind": "MANUAL",
                                                  "timeZone": "UTC",
                                                  "maxAttempts": 1,
                                                  "retryBackoffSeconds": 1,
                                                  "timeoutSeconds": 5
                                                }
                                                """))
                        .andExpect(status().isCreated())
                        .andReturn();
        return UUID.fromString(JsonPath.read(result.getResponse().getContentAsString(), "$.id"));
    }

    private UUID insertDeadRun(UUID jobId, UUID userId) {
        UUID runId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-24T10:00:00Z");
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, state, attempt_count, max_attempts,
                    finished_at, error_message, created_at, updated_at
                ) VALUES (?, ?, 'MANUAL', 'DEAD', 1, 1, ?, 'failed', ?, ?)
                """,
                runId,
                jobId,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now));
        return runId;
    }

    private void cleanup() {
        jdbc.update("DELETE FROM run_diagnosis");
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private record AuthSession(String token, UUID userId) {
    }
}
