package com.taskforge.api.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.repository.AppUserRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@Import({RunHistoryIntegrationTest.FixedClockConfig.class, TestHostResolverConfig.class})
class RunHistoryIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String PASSWORD = "CorrectHorseBatteryStaple1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearDatabase() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void listsRunsWithStateFilterPaginationAndNewestFirstOrdering() throws Exception {
        AuthSession session = registerAndLogin("history@example.com");
        String jobId = createManualHttpJob(session.token(), "History Job");
        UUID job = UUID.fromString(jobId);

        UUID run1 = insertRun(job, "SUCCEEDED", 1, NOW.plusSeconds(10));
        UUID run2 = insertRun(job, "DEAD", 1, NOW.plusSeconds(20));
        UUID run3 = insertRun(job, "RETRY_WAIT", 1, NOW.plusSeconds(30));
        UUID run4 = insertRun(job, "PENDING", 0, NOW.plusSeconds(40));
        UUID run5 = insertRun(job, "DEAD", 1, NOW.plusSeconds(50));

        MvcResult all =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", job)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.totalElements").value(5))
                        .andReturn();
        List<String> orderedIds =
                JsonPath.read(all.getResponse().getContentAsString(), "$.content[*].id");
        assertEquals(
                List.of(run5.toString(), run4.toString(), run3.toString(), run2.toString(), run1.toString()),
                orderedIds);

        MvcResult filtered =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", job)
                                        .param("state", "DEAD")
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.totalElements").value(2))
                        .andReturn();
        List<String> deadIds =
                JsonPath.read(filtered.getResponse().getContentAsString(), "$.content[*].id");
        assertEquals(List.of(run5.toString(), run2.toString()), deadIds);

        MvcResult paged =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", job)
                                        .param("page", "1")
                                        .param("size", "2")
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.page").value(1))
                        .andExpect(jsonPath("$.size").value(2))
                        .andExpect(jsonPath("$.totalPages").value(3))
                        .andReturn();
        List<String> pageIds =
                JsonPath.read(paged.getResponse().getContentAsString(), "$.content[*].id");
        assertEquals(List.of(run3.toString(), run2.toString()), pageIds);
    }

    @Test
    void capsHistoryPageSizeAtOneHundred() throws Exception {
        AuthSession session = registerAndLogin("cap@example.com");
        UUID job = UUID.fromString(createManualHttpJob(session.token(), "Large History"));
        for (int i = 0; i < 105; i++) {
            insertRun(job, "PENDING", 0, NOW.plusSeconds(i));
        }

        MvcResult result =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", job)
                                        .param("size", "1000")
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.size").value(100))
                        .andExpect(jsonPath("$.totalElements").value(105))
                        .andExpect(jsonPath("$.totalPages").value(2))
                        .andExpect(jsonPath("$.content.length()").value(100))
                        .andReturn();

        MvcResult secondPage =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", job)
                                        .param("page", "1")
                                        .param("size", "1000")
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.content.length()").value(5))
                        .andReturn();
        assertFalse(result.getResponse().getContentAsString().isEmpty());
        assertFalse(secondPage.getResponse().getContentAsString().isEmpty());
    }

    @Test
    void returnsRunDetailWithEveryAttemptAndLogsInOrder() throws Exception {
        AuthSession session = registerAndLogin("detail@example.com");
        UUID job = UUID.fromString(createManualHttpJob(session.token(), "Detail Job"));
        UUID worker = UUID.randomUUID();
        insertWorker(worker);
        UUID runId = UUID.randomUUID();
        Instant started = NOW.plusSeconds(100);
        Instant finished = started.plusSeconds(20);
        insertDetailedRun(
                job, runId, "SUCCEEDED", 2, 3, started, finished, "summary", "output", null, null);
        long attempt1 = insertAttempt(runId, 1, worker, "FAILED", started, started.plusSeconds(5), "first failed");
        long attempt2 = insertAttempt(runId, 2, worker, "SUCCEEDED", started.plusSeconds(6), finished, null);
        insertLog(runId, attempt1, started.plusSeconds(1), "INFO", "first log");
        insertLog(runId, attempt1, started.plusSeconds(2), "WARN", "second log");
        insertLog(runId, attempt1, started.plusSeconds(3), "ERROR", "third log");
        insertLog(runId, attempt2, finished, "INFO", "fourth log");
        insertLog(runId, attempt2, finished.plusSeconds(1), "INFO", "fifth log");

        MvcResult detail =
                mockMvc.perform(
                                get("/api/runs/{id}", runId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.id").value(runId.toString()))
                        .andExpect(jsonPath("$.state").value("SUCCEEDED"))
                        .andExpect(jsonPath("$.attempts.length()").value(2))
                        .andExpect(jsonPath("$.attempts[0].attemptNo").value(1))
                        .andExpect(jsonPath("$.attempts[0].status").value("FAILED"))
                        .andExpect(jsonPath("$.attempts[0].workerId").value(worker.toString()))
                        .andExpect(jsonPath("$.attempts[0].errorMessage").value("first failed"))
                        .andExpect(jsonPath("$.attempts[1].attemptNo").value(2))
                        .andExpect(jsonPath("$.attempts[1].status").value("SUCCEEDED"))
                        .andExpect(jsonPath("$.attempts[1].workerId").value(worker.toString()))
                        .andExpect(jsonPath("$.attempts[1].finishedAt").value(finished.toString()))
                        .andReturn();
        assertFalse(detail.getResponse().getContentAsString().isEmpty());

        MvcResult firstLogsPage =
                mockMvc.perform(
                                get("/api/runs/{id}/logs", runId)
                                        .param("page", "0")
                                        .param("size", "2")
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.totalElements").value(5))
                        .andExpect(jsonPath("$.content.length()").value(2))
                        .andExpect(jsonPath("$.content[0].message").value("first log"))
                        .andExpect(jsonPath("$.content[1].message").value("second log"))
                        .andReturn();
        assertFalse(firstLogsPage.getResponse().getContentAsString().isEmpty());

        mockMvc.perform(
                        get("/api/runs/{id}/logs", runId)
                                .param("page", "1")
                                .param("size", "2")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].message").value("third log"))
                .andExpect(jsonPath("$.content[1].message").value("fourth log"));

        mockMvc.perform(
                        get("/api/runs/{id}/logs", runId)
                                .param("page", "2")
                                .param("size", "2")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].message").value("fifth log"));
    }

    @Test
    void historySurvivesJobEditSoftDeleteAndIsVisibleToOtherAuthenticatedUsers() throws Exception {
        AuthSession creator = registerAndLogin("creator-history@example.com");
        String jobId = createManualHttpJob(creator.token(), "Editable Job");
        UUID job = UUID.fromString(jobId);
        UUID runId = insertRun(job, "SUCCEEDED", 1, NOW.plusSeconds(10));

        mockMvc.perform(
                        put("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(creator.token()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "name": "Edited Job",
                                          "jobType": "HTTP",
                                          "params": {"url": "http://example.com/changed"},
                                          "scheduleKind": "MANUAL",
                                          "timeZone": "UTC",
                                          "maxAttempts": 3,
                                          "retryBackoffSeconds": 10,
                                          "timeoutSeconds": 5,
                                          "version": 0
                                        }
                                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Edited Job"));

        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .header("Authorization", bearer(creator.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(runId.toString()));

        AuthSession otherUser = registerAndLogin("other-history@example.com");
        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .header("Authorization", bearer(otherUser.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
        mockMvc.perform(
                        get("/api/runs/{id}", runId)
                                .header("Authorization", bearer(otherUser.token())))
                .andExpect(status().isOk());
        mockMvc.perform(
                        get("/api/runs/{id}/logs", runId)
                                .header("Authorization", bearer(otherUser.token())))
                .andExpect(status().isOk());

        mockMvc.perform(
                        delete("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(creator.token())))
                .andExpect(status().isNoContent());

        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .header("Authorization", bearer(otherUser.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(runId.toString()));
        mockMvc.perform(
                        get("/api/runs/{id}", runId)
                                .header("Authorization", bearer(otherUser.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(jobId));
    }

    @Test
    void runDetailExposesSummaryAndBoundedOutputPreview() throws Exception {
        AuthSession session = registerAndLogin("preview@example.com");
        String jobId = createManualHttpJob(session.token(), "Preview Job");
        UUID job = UUID.fromString(jobId);
        UUID runId = UUID.randomUUID();
        StringBuilder output = new StringBuilder();
        for (int line = 1; line <= 60; line++) {
            output.append("line ").append(line).append('\n');
        }
        insertDetailedRun(
                job,
                runId,
                "SUCCEEDED",
                1,
                3,
                NOW.plusSeconds(100),
                NOW.plusSeconds(110),
                "REPORT jobs-summary generated",
                output.toString(),
                null,
                null);

        MvcResult detail =
                mockMvc.perform(
                                get("/api/runs/{id}", runId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.resultSummary").value("REPORT jobs-summary generated"))
                        .andExpect(jsonPath("$.resultOutputAvailable").value(true))
                        .andReturn();
        String preview =
                JsonPath.read(
                        detail.getResponse().getContentAsString(), "$.resultOutputPreview");
        assertTrue(preview.startsWith("line 1\nline 2\n"));
        assertTrue(preview.endsWith("line 50\n"), preview);
        assertFalse(preview.contains("line 51"));

        UUID longRunId = UUID.randomUUID();
        insertDetailedRun(
                job,
                longRunId,
                "SUCCEEDED",
                1,
                3,
                NOW.plusSeconds(120),
                NOW.plusSeconds(130),
                "long output",
                "a".repeat(20_000),
                null,
                null);
        MvcResult longDetail =
                mockMvc.perform(
                                get("/api/runs/{id}", longRunId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        String longPreview =
                JsonPath.read(
                        longDetail.getResponse().getContentAsString(), "$.resultOutputPreview");
        assertEquals(8192, longPreview.length());

        UUID noOutputRunId = insertRun(job, "SUCCEEDED", 1, NOW.plusSeconds(140));
        MvcResult noOutput =
                mockMvc.perform(
                                get("/api/runs/{id}", noOutputRunId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.resultOutputAvailable").value(false))
                        .andReturn();
        assertTrue(
                JsonPath.read(noOutput.getResponse().getContentAsString(), "$.resultOutputPreview")
                        == null);
    }

    @Test
    void downloadsStoredOutputWithCsvHeadersAndSafeFilenameForAnyAuthenticatedUser()
            throws Exception {
        AuthSession owner = registerAndLogin("report-owner@example.com");
        AuthSession other = registerAndLogin("report-reader@example.com");
        String jobId = createManualHttpJob(owner.token(), "Daily/Report: Q1");
        UUID job = UUID.fromString(jobId);
        UUID runId = UUID.randomUUID();
        String csv = "job_id,name\nabc,\"hello, world\"\n";
        insertDetailedRun(
                job,
                runId,
                "SUCCEEDED",
                1,
                3,
                NOW.plusSeconds(200),
                NOW.plusSeconds(210),
                "REPORT jobs-summary generated",
                csv,
                null,
                null);

        for (AuthSession session : List.of(owner, other)) {
            mockMvc.perform(
                            get("/api/runs/{id}/output", runId)
                                    .header("Authorization", bearer(session.token())))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType(MediaType.valueOf("text/csv")))
                    .andExpect(content().string(csv))
                    .andExpect(
                            header().string(
                                    "Content-Disposition",
                                    "attachment; filename=\"Daily-Report-Q1-"
                                            + runId
                                            + ".csv\""))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        }
    }

    @Test
    void outputDownloadReturns404WithoutOutputAndAllowsTheOneMebibyteBoundary() throws Exception {
        AuthSession session = registerAndLogin("output-errors@example.com");
        UUID job = UUID.fromString(createManualHttpJob(session.token(), "Output Errors Job"));
        UUID noOutputRunId = insertRun(job, "SUCCEEDED", 1, NOW.plusSeconds(300));

        mockMvc.perform(
                        get("/api/runs/{id}/output", noOutputRunId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RUN_OUTPUT_NOT_FOUND"));

        mockMvc.perform(
                        get("/api/runs/{id}/output", UUID.randomUUID())
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RUN_NOT_FOUND"));

        UUID boundaryRunId = UUID.randomUUID();
        String boundary = "x".repeat(1024 * 1024);
        insertDetailedRun(
                job,
                boundaryRunId,
                "SUCCEEDED",
                1,
                3,
                NOW.plusSeconds(310),
                NOW.plusSeconds(320),
                "boundary",
                boundary,
                null,
                null);
        mockMvc.perform(
                        get("/api/runs/{id}/output", boundaryRunId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Length", Integer.toString(1024 * 1024)));
    }

    @Test
    void redactsSecretsFromRunDetailLogsAndParameters() throws Exception {
        AuthSession session = registerAndLogin("redact-history@example.com");
        String jobId = createManualHttpJob(session.token(), "Secret Job");
        UUID job = UUID.fromString(jobId);
        UUID worker = UUID.randomUUID();
        insertWorker(worker);
        UUID runId = UUID.randomUUID();
        Instant started = NOW.plusSeconds(200);
        String secretToken = "history-secret-token-value";
        String secretPassword = "history-secret-password-value";
        insertDetailedRun(
                job,
                runId,
                "SUCCEEDED",
                2,
                3,
                started,
                started.plusSeconds(10),
                "Authorization: Bearer " + secretToken,
                "password=" + secretPassword,
                null,
                null);
        long attempt1 = insertAttempt(runId, 1, worker, "FAILED", started, started.plusSeconds(2),
                "Authorization: Bearer " + secretToken + " password=" + secretPassword);
        insertAttempt(runId, 2, worker, "SUCCEEDED", started.plusSeconds(3), started.plusSeconds(10), null);
        insertLog(runId, attempt1, started.plusSeconds(1), "ERROR",
                "Authorization: Bearer " + secretToken);
        insertLog(runId, attempt1, started.plusSeconds(2), "WARN", "password=" + secretPassword);

        String runBody =
                mockMvc.perform(
                                get("/api/runs/{id}", runId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String runsBody =
                mockMvc.perform(
                                get("/api/jobs/{id}/runs", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String logsBody =
                mockMvc.perform(
                                get("/api/runs/{id}/logs", runId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String jobBody =
                mockMvc.perform(
                                get("/api/jobs/{id}", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        for (String body : List.of(runBody, runsBody, logsBody, jobBody)) {
            assertFalse(body.contains(secretToken), "token leaked in API response: " + body);
            assertFalse(body.contains(secretPassword), "password leaked in API response: " + body);
        }
        assertTrue(runBody.contains("[REDACTED]"));
        assertTrue(logsBody.contains("[REDACTED]"));
        assertTrue(jobBody.contains("[REDACTED]"));
    }

    @Test
    void requiresAuthenticationAndReturnsStandardErrors() throws Exception {
        AuthSession session = registerAndLogin("errors-history@example.com");
        String jobId = createManualHttpJob(session.token(), "Errors Job");
        UUID runId = insertRun(UUID.fromString(jobId), "PENDING", 0, NOW.plusSeconds(10));

        for (String path : List.of(
                "/api/jobs/" + jobId + "/runs",
                "/api/runs/" + runId,
                "/api/runs/" + runId + "/logs",
                "/api/runs/" + runId + "/output")) {
            mockMvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.status").value(401))
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                    .andExpect(jsonPath("$.message").exists())
                    .andExpect(jsonPath("$.path").value(path))
                    .andExpect(jsonPath("$.timestamp").exists());
        }

        mockMvc.perform(
                        get("/api/jobs/{id}/runs", UUID.randomUUID())
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        mockMvc.perform(
                        get("/api/runs/{id}", UUID.randomUUID())
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RUN_NOT_FOUND"));
        mockMvc.perform(
                        get("/api/runs/{id}/logs", UUID.randomUUID())
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RUN_NOT_FOUND"));
        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .param("page", "-1")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .param("size", "0")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGE_SIZE"));
        mockMvc.perform(
                        get("/api/jobs/{id}/runs", jobId)
                                .param("state", "BOGUS")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private UUID insertRun(UUID jobId, String state, int attemptCount, Instant createdAt) {
        UUID runId = UUID.randomUUID();
        boolean waiting = state.equals("PENDING") || state.equals("RETRY_WAIT");
        Instant nextAttemptAt = waiting ? createdAt.plusSeconds(5) : null;
        Instant finishedAt = waiting ? null : createdAt.plusSeconds(10);
        insertDetailedRun(
                jobId,
                runId,
                state,
                attemptCount,
                3,
                createdAt,
                finishedAt,
                null,
                null,
                null,
                nextAttemptAt);
        return runId;
    }

    private void insertDetailedRun(
            UUID jobId,
            UUID runId,
            String state,
            int attemptCount,
            int maxAttempts,
            Instant createdAt,
            Instant finishedAt,
            String resultSummary,
            String resultOutput,
            String errorMessage,
            Instant nextAttemptAt) {
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, scheduled_for, state, attempt_count,
                    max_attempts, next_attempt_at, claimed_by, claim_token, lease_expires_at,
                    started_at, finished_at, result_output, result_summary, error_message,
                    created_at, updated_at
                ) VALUES (?, ?, 'MANUAL', NULL, ?, ?, ?, ?, NULL, NULL, NULL, ?, ?, ?, ?, ?, ?, ?)
                """,
                runId,
                jobId,
                state,
                attemptCount,
                maxAttempts,
                toTimestamp(nextAttemptAt),
                toTimestamp(createdAt),
                toTimestamp(finishedAt),
                resultOutput,
                resultSummary,
                errorMessage,
                toTimestamp(createdAt),
                toTimestamp(createdAt));
    }

    private long insertAttempt(
            UUID runId,
            int attemptNo,
            UUID workerId,
            String status,
            Instant startedAt,
            Instant finishedAt,
            String errorMessage) {
        UUID claimToken = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO job_run_attempt (
                    run_id, attempt_no, worker_id, claim_token, status, started_at,
                    heartbeat_at, lease_expires_at, finished_at, error_message
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                runId,
                attemptNo,
                workerId,
                claimToken,
                status,
                toTimestamp(startedAt),
                toTimestamp(startedAt),
                toTimestamp(startedAt.plusSeconds(30)),
                toTimestamp(finishedAt),
                errorMessage);
        return jdbc.queryForObject(
                "SELECT id FROM job_run_attempt WHERE claim_token = ?",
                Long.class,
                claimToken);
    }

    private void insertLog(
            UUID runId, long attemptId, Instant ts, String level, String message) {
        jdbc.update(
                "INSERT INTO run_log (run_id, attempt_id, ts, level, message) VALUES (?, ?, ?, ?, ?)",
                runId,
                attemptId,
                toTimestamp(ts),
                level,
                message);
    }

    private void insertWorker(UUID workerId) {
        jdbc.update(
                """
                INSERT INTO worker (worker_id, hostname, pid, version, started_at, last_heartbeat_at)
                VALUES (?, 'history-host', 100, 'test', ?, ?)
                """,
                workerId,
                toTimestamp(NOW),
                toTimestamp(NOW));
    }

    private static OffsetDateTime toTimestamp(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private String createManualHttpJob(String token, String name) throws Exception {
        MvcResult result =
                mockMvc.perform(
                                post("/api/jobs")
                                        .header("Authorization", bearer(token))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {
                                                  "name": "%s",
                                                  "jobType": "HTTP",
                                                  "params": {
                                                    "url": "http://example.com/hook",
                                                    "headers": {"Authorization": "Bearer history-secret-token-value"},
                                                    "password": "history-secret-password-value"
                                                  },
                                                  "scheduleKind": "MANUAL",
                                                  "timeZone": "UTC",
                                                  "maxAttempts": 3,
                                                  "retryBackoffSeconds": 10,
                                                  "timeoutSeconds": 5
                                                }
                                                """
                                                        .formatted(name)))
                        .andExpect(status().isCreated())
                        .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private AuthSession registerAndLogin(String email) throws Exception {
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"email":"%s","password":"%s"}
                                        """
                                                .formatted(email, PASSWORD)))
                .andExpect(status().isCreated());
        AppUser user = userRepository.findByUsername(email).orElseThrow();
        MvcResult login =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"email":"%s","password":"%s"}
                                                """
                                                        .formatted(email, PASSWORD)))
                        .andExpect(status().isOk())
                        .andReturn();
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.token");
        return new AuthSession(token, user.getId());
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private record AuthSession(String token, UUID userId) {
    }

    @TestConfiguration
    static class FixedClockConfig {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
