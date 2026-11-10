package com.taskforge.api.job;

import static org.hamcrest.Matchers.hasKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Job;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@Import({JobIntegrationTest.FixedClockConfig.class, TestHostResolverConfig.class})
class JobIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
    private static final String PASSWORD = "CorrectHorseBatteryStaple1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobRunRepository jobRunRepository;

    @BeforeEach
    void clearDatabase() {
        jobRunRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void createsReadsAndPersistsACronJobWithTheCorrectNextRun() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");

        MvcResult result =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Daily Report",
                          "jobType": "REPORT",
                          "params": {"reportName": "jobs-summary"},
                          "scheduleKind": "CRON",
                          "cronExpression": "0 30 2 * * *",
                          "timeZone": "America/New_York",
                          "maxAttempts": 3,
                          "retryBackoffSeconds": 60,
                          "timeoutSeconds": 30
                        }
                        """);
        String body = result.getResponse().getContentAsString();
        String jobId = JsonPath.read(body, "$.id");

        assertEquals(201, result.getResponse().getStatus());
        assertEquals("2026-12-22T07:30:00Z", JsonPath.read(body, "$.nextRunAt"));
        assertEquals(session.userId().toString(), JsonPath.read(body, "$.createdBy"));
        assertEquals(session.userId().toString(), JsonPath.read(body, "$.updatedBy"));

        Job stored = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();
        assertEquals("America/New_York", stored.getTimeZone());
        assertEquals("jobs-summary", stored.getParams().get("reportName"));
        assertEquals(0L, stored.getVersion());

        mockMvc.perform(get("/api/jobs/{id}", jobId).header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Daily Report"))
                .andExpect(jsonPath("$.nextRunAt").value("2026-12-22T07:30:00Z"));
    }

    @Test
    void supportsAllJobTypesAndScheduleKindsAndRedactsSecretsInResponses() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");

        MvcResult httpResult =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Webhook",
                          "jobType": "HTTP",
                          "params": {
                            "url": "https://api.example.com/hook",
                            "method": "POST",
                            "headers": {"Authorization": "Bearer super-secret"}
                          },
                          "scheduleKind": "MANUAL",
                          "timeZone": "UTC",
                          "maxAttempts": 2,
                          "retryBackoffSeconds": 10,
                          "timeoutSeconds": 15
                        }
                        """);
        String httpBody = httpResult.getResponse().getContentAsString();
        assertFalse(httpBody.contains("super-secret"));
        assertEquals("[REDACTED]", JsonPath.read(httpBody, "$.params.headers.Authorization"));
        String httpJobId = JsonPath.read(httpBody, "$.id");
        Job storedHttp = jobRepository.findById(UUID.fromString(httpJobId)).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> headers = (Map<String, Object>) storedHttp.getParams().get("headers");
        assertEquals("Bearer super-secret", headers.get("Authorization"));

        MvcResult emailResult =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Welcome Email",
                          "jobType": "EMAIL",
                          "params": {"to": "user@example.com", "subject": "Hello", "body": "Welcome"},
                          "scheduleKind": "MANUAL",
                          "timeZone": "UTC"
                        }
                        """);
        String emailBody = emailResult.getResponse().getContentAsString();
        assertEquals(3, ((Number) JsonPath.read(emailBody, "$.maxAttempts")).intValue());
        assertEquals(60, ((Number) JsonPath.read(emailBody, "$.retryBackoffSeconds")).intValue());
        assertEquals(60, ((Number) JsonPath.read(emailBody, "$.timeoutSeconds")).intValue());
        assertNull(JsonPath.read(emailBody, "$.nextRunAt"));

        MvcResult onceResult =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "One Time Report",
                          "jobType": "REPORT",
                          "params": {"reportName": "jobs-summary"},
                          "scheduleKind": "ONCE",
                          "oneTimeAt": "2026-12-21T11:00:00Z",
                          "timeZone": "UTC"
                        }
                        """);
        assertEquals(
                "2026-12-21T11:00:00Z",
                JsonPath.read(onceResult.getResponse().getContentAsString(), "$.nextRunAt"));
    }

    @Test
    void rejectsInvalidCronZoneOneTimeAndJobParametersAtSaveTime() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");

        expectValidationError(
                session.token(),
                """
                {"name":"Bad Cron","jobType":"REPORT","params":{"reportName":"x"},"scheduleKind":"CRON","cronExpression":"bad","timeZone":"UTC"}
                """,
                "cronExpression");
        expectValidationError(
                session.token(),
                """
                {"name":"Bad Zone","jobType":"REPORT","params":{"reportName":"x"},"scheduleKind":"CRON","cronExpression":"0 0 * * * *","timeZone":"Mars/Olympus"}
                """,
                "timeZone");
        expectValidationError(
                session.token(),
                """
                {"name":"Past Once","jobType":"REPORT","params":{"reportName":"x"},"scheduleKind":"ONCE","oneTimeAt":"2026-12-21T09:00:00Z","timeZone":"UTC"}
                """,
                "oneTimeAt");
        expectValidationError(
                session.token(),
                """
                {"name":"Disallowed HTTP","jobType":"HTTP","params":{"url":"https://evil.example/hook"},"scheduleKind":"MANUAL","timeZone":"UTC"}
                """,
                "params.url");
        expectValidationError(
                session.token(),
                """
                {"name":"Missing Email","jobType":"EMAIL","params":{"subject":"Hi","body":"Body"},"scheduleKind":"MANUAL","timeZone":"UTC"}
                """,
                "params.to");
        expectValidationError(
                session.token(),
                """
                {"name":"Missing Report","jobType":"REPORT","params":{},"scheduleKind":"MANUAL","timeZone":"UTC"}
                """,
                "params.reportName");
    }

    @Test
    void enforcesUniqueActiveJobNamesIgnoringCase() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");
        createJob(session.token(), reportManualJson("Daily Job"));

        mockMvc.perform(
                        post("/api/jobs")
                                .header("Authorization", bearer(session.token()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(reportManualJson("daily job")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_JOB_NAME"));
    }

    @Test
    void paginatesAndCapsThePageSize() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");
        createJob(session.token(), reportManualJson("One"));
        createJob(session.token(), reportManualJson("Two"));
        createJob(session.token(), reportManualJson("Three"));

        mockMvc.perform(
                        get("/api/jobs")
                                .param("page", "0")
                                .param("size", "500")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.content.length()").value(3))
                .andExpect(jsonPath("$.totalElements").value(3));

        mockMvc.perform(
                        get("/api/jobs")
                                .param("page", "1")
                                .param("size", "2")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.content.length()").value(1));
    }

    @Test
    void updatesJobsWithAuditTrailOptimisticVersionAndRedactedSecretPreservation()
            throws Exception {
        AuthSession creator = registerAndLogin("creator@example.com");
        AuthSession editor = registerAndLogin("editor@example.com");
        MvcResult created =
                createJob(
                        creator.token(),
                        """
                        {
                          "name": "Mutable Webhook",
                          "jobType": "HTTP",
                          "params": {
                            "url": "https://api.example.com/hook",
                            "headers": {"Authorization": "Bearer original-secret"}
                          },
                          "scheduleKind": "MANUAL",
                          "timeZone": "UTC"
                        }
                        """);
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        MvcResult updated =
                mockMvc.perform(
                                put("/api/jobs/{id}", jobId)
                                        .header("Authorization", bearer(editor.token()))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {
                                                  "name": "Updated Webhook",
                                                  "jobType": "HTTP",
                                                  "params": {
                                                    "url": "https://api.example.com/v2",
                                                    "headers": {"Authorization": "[REDACTED]"}
                                                  },
                                                  "scheduleKind": "CRON",
                                                  "cronExpression": "0 0 * * * *",
                                                  "timeZone": "UTC",
                                                  "maxAttempts": 2,
                                                  "retryBackoffSeconds": 5,
                                                  "timeoutSeconds": 20,
                                                  "version": 0
                                                }
                                                """))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.name").value("Updated Webhook"))
                        .andExpect(jsonPath("$.version").value(1))
                        .andExpect(jsonPath("$.createdBy").value(creator.userId().toString()))
                        .andExpect(jsonPath("$.updatedBy").value(editor.userId().toString()))
                        .andExpect(
                                jsonPath("$.params.headers.Authorization").value("[REDACTED]"))
                        .andReturn();
        assertFalse(updated.getResponse().getContentAsString().contains("original-secret"));

        Job stored = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> headers = (Map<String, Object>) stored.getParams().get("headers");
        assertEquals("Bearer original-secret", headers.get("Authorization"));
        assertEquals(editor.userId(), stored.getUpdatedBy());

        mockMvc.perform(
                        put("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(editor.token()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "name": "Stale Update",
                                          "jobType": "REPORT",
                                          "params": {"reportName": "x"},
                                          "scheduleKind": "MANUAL",
                                          "timeZone": "UTC",
                                          "version": 0
                                        }
                                        """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"));
    }

    @Test
    void concurrentUpdatesToTheSameJobProduceOneSuccessAndOneConflict() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");
        MvcResult created = createJob(session.token(), reportManualJson("Concurrent Job"));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Integer> first =
                    updateAfterLatch(
                            start,
                            jobId,
                            session.token(),
                            """
                            {"name":"Concurrent A","jobType":"REPORT","params":{"reportName":"a"},"scheduleKind":"MANUAL","timeZone":"UTC","version":0}
                            """);
            Callable<Integer> second =
                    updateAfterLatch(
                            start,
                            jobId,
                            session.token(),
                            """
                            {"name":"Concurrent B","jobType":"REPORT","params":{"reportName":"b"},"scheduleKind":"MANUAL","timeZone":"UTC","version":0}
                            """);
            Future<Integer> firstResult = executor.submit(first);
            Future<Integer> secondResult = executor.submit(second);
            start.countDown();
            Set<Integer> statuses = Set.of(firstResult.get(), secondResult.get());
            assertEquals(Set.of(200, 409), statuses);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void lifecycleOperationsUpdateAuditStateAndRetainASoftDeletedRow() throws Exception {
        AuthSession creator = registerAndLogin("creator@example.com");
        AuthSession editor = registerAndLogin("editor@example.com");
        MvcResult created = createJob(creator.token(), reportManualJson("Lifecycle Job"));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(
                        post("/api/jobs/{id}/disable", jobId)
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.updatedBy").value(editor.userId().toString()))
                .andExpect(jsonPath("$.version").value(1));

        mockMvc.perform(
                        post("/api/jobs/{id}/enable", jobId)
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.createdBy").value(creator.userId().toString()))
                .andExpect(jsonPath("$.updatedBy").value(editor.userId().toString()))
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(
                        delete("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isNoContent());

        mockMvc.perform(
                        get("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));

        Job stored = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();
        assertFalse(stored.isEnabled());
        assertTrue(stored.getDeletedAt() != null);
        assertEquals(creator.userId(), stored.getCreatedBy());
        assertEquals(editor.userId(), stored.getUpdatedBy());
        assertEquals(3L, stored.getVersion());

        mockMvc.perform(
                        get("/api/jobs")
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));

        mockMvc.perform(
                        post("/api/jobs/{id}/enable", jobId)
                                .header("Authorization", bearer(editor.token())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
    }

    @Test
    void softDeletedJobNamesCanBeReusedWhileTheOldHistoryRowRemains() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");
        MvcResult first = createJob(session.token(), reportManualJson("Reusable Name"));
        String firstId = JsonPath.read(first.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(
                        delete("/api/jobs/{id}", firstId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNoContent());

        MvcResult second = createJob(session.token(), reportManualJson("reusable name"));
        String secondId = JsonPath.read(second.getResponse().getContentAsString(), "$.id");

        assertFalse(firstId.equals(secondId));
        assertTrue(jobRepository.findById(UUID.fromString(firstId)).orElseThrow().getDeletedAt() != null);
        assertNull(jobRepository.findById(UUID.fromString(secondId)).orElseThrow().getDeletedAt());
    }

    @Test
    void concurrentDisableAndDeleteAreSerializedWithoutLosingTheSoftDelete() throws Exception {
        AuthSession session = registerAndLogin("creator@example.com");
        MvcResult created = createJob(session.token(), reportManualJson("Race Job"));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> disable =
                    () -> {
                        start.await();
                        return mockMvc.perform(
                                        post("/api/jobs/{id}/disable", jobId)
                                                .header(
                                                        "Authorization",
                                                        bearer(session.token())))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    };
            Callable<Integer> delete =
                    () -> {
                        start.await();
                        return mockMvc.perform(
                                        delete("/api/jobs/{id}", jobId)
                                                .header(
                                                        "Authorization",
                                                        bearer(session.token())))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    };
            Future<Integer> disableResult = executor.submit(disable);
            Future<Integer> deleteResult = executor.submit(delete);
            start.countDown();

            Set<Integer> statuses = Set.of(disableResult.get(), deleteResult.get());
            assertTrue(statuses.contains(204));
            assertTrue(statuses.equals(Set.of(200, 204)) || statuses.equals(Set.of(204, 404)));
        } finally {
            executor.shutdownNow();
        }

        Job stored = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();
        assertFalse(stored.isEnabled());
        assertTrue(stored.getDeletedAt() != null);
    }

    @Test
    void rejectsUnauthenticatedJobRequests() throws Exception {
        mockMvc.perform(get("/api/jobs"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void keepsNextRunAtCorrectAcrossUpdateEnableDisableAndDelete() throws Exception {
        AuthSession session = registerAndLogin("schedule-fields@example.com");
        MvcResult created =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Schedule Fields",
                          "jobType": "REPORT",
                          "params": {"reportName": "summary"},
                          "scheduleKind": "CRON",
                          "cronExpression": "0 30 2 * * *",
                          "timeZone": "America/New_York"
                        }
                        """);
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        assertEquals(
                "2026-12-22T07:30:00Z",
                JsonPath.read(created.getResponse().getContentAsString(), "$.nextRunAt"));

        MvcResult disabled =
                mockMvc.perform(
                                post("/api/jobs/{id}/disable", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        assertNull(JsonPath.read(disabled.getResponse().getContentAsString(), "$.nextRunAt"));
        assertNull(
                jobRepository.findById(UUID.fromString(jobId)).orElseThrow().getNextRunAt());

        MvcResult enabled =
                mockMvc.perform(
                                post("/api/jobs/{id}/enable", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        assertEquals(
                "2026-12-22T07:30:00Z",
                JsonPath.read(enabled.getResponse().getContentAsString(), "$.nextRunAt"));

        MvcResult updated =
                mockMvc.perform(
                                put("/api/jobs/{id}", jobId)
                                        .header("Authorization", bearer(session.token()))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {
                                                  "name": "Schedule Fields",
                                                  "jobType": "REPORT",
                                                  "params": {"reportName": "summary"},
                                                  "scheduleKind": "CRON",
                                                  "cronExpression": "0 0 * * * *",
                                                  "timeZone": "UTC",
                                                  "version": 2
                                                }
                                                """))
                        .andExpect(status().isOk())
                        .andReturn();
        String updatedBody = updated.getResponse().getContentAsString();
        assertEquals(
                "2026-12-21T11:00:00Z",
                JsonPath.read(updatedBody, "$.nextRunAt"));
        int versionAfterUpdate = ((Number) JsonPath.read(updatedBody, "$.version")).intValue();

        mockMvc.perform(
                        post("/api/jobs/{id}/disable", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk());

        MvcResult updatedWhileDisabled =
                mockMvc.perform(
                                put("/api/jobs/{id}", jobId)
                                        .header("Authorization", bearer(session.token()))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {
                                                  "name": "Schedule Fields",
                                                  "jobType": "REPORT",
                                                  "params": {"reportName": "summary"},
                                                  "scheduleKind": "CRON",
                                                  "cronExpression": "0 15 * * * *",
                                                  "timeZone": "UTC",
                                                  "version": %d
                                                }
                                                """
                                                        .formatted(versionAfterUpdate + 1)))
                        .andExpect(status().isOk())
                        .andReturn();
        assertNull(
                JsonPath.read(
                        updatedWhileDisabled.getResponse().getContentAsString(),
                        "$.nextRunAt"));

        MvcResult reenabled =
                mockMvc.perform(
                                post("/api/jobs/{id}/enable", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        assertEquals(
                "2026-12-21T10:15:00Z",
                JsonPath.read(reenabled.getResponse().getContentAsString(), "$.nextRunAt"));

        mockMvc.perform(
                        delete("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNoContent());
        assertNull(
                jobRepository.findById(UUID.fromString(jobId)).orElseThrow().getNextRunAt());

        MvcResult manual =
                createJob(session.token(), reportManualJson("Manual Schedule Fields"));
        String manualId = JsonPath.read(manual.getResponse().getContentAsString(), "$.id");
        MvcResult manualEnabled =
                mockMvc.perform(
                                post("/api/jobs/{id}/enable", manualId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        assertNull(
                JsonPath.read(manualEnabled.getResponse().getContentAsString(), "$.nextRunAt"));

        MvcResult once =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Once Schedule Fields",
                          "jobType": "REPORT",
                          "params": {"reportName": "summary"},
                          "scheduleKind": "ONCE",
                          "oneTimeAt": "2026-12-21T11:00:00Z",
                          "timeZone": "UTC"
                        }
                        """);
        String onceId = JsonPath.read(once.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(
                        post("/api/jobs/{id}/disable", onceId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk());
        MvcResult onceEnabled =
                mockMvc.perform(
                                post("/api/jobs/{id}/enable", onceId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isOk())
                        .andReturn();
        assertEquals(
                "2026-12-21T11:00:00Z",
                JsonPath.read(onceEnabled.getResponse().getContentAsString(), "$.nextRunAt"));
    }

    @Test
    void previewsUpcomingRunTimesWithACappedCount() throws Exception {
        AuthSession session = registerAndLogin("preview@example.com");
        MvcResult created =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Preview Job",
                          "jobType": "REPORT",
                          "params": {"reportName": "summary"},
                          "scheduleKind": "CRON",
                          "cronExpression": "0 0 * * * *",
                          "timeZone": "UTC"
                        }
                        """);
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheduleKind").value("CRON"))
                .andExpect(jsonPath("$.nextRunTimes.length()").value(5))
                .andExpect(jsonPath("$.nextRunTimes[0]").value("2026-12-21T11:00:00Z"))
                .andExpect(jsonPath("$.nextRunTimes[4]").value("2026-12-21T15:00:00Z"));

        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", jobId)
                                .param("count", "25")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextRunTimes.length()").value(20));

        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", jobId)
                                .param("count", "0")
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PREVIEW_COUNT"));

        mockMvc.perform(get("/api/jobs/{id}/schedule-preview", jobId))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", UUID.randomUUID())
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNotFound());

        MvcResult manual =
                createJob(session.token(), reportManualJson("Preview Manual"));
        String manualId = JsonPath.read(manual.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", manualId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextRunTimes.length()").value(0));

        MvcResult once =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Preview Once",
                          "jobType": "REPORT",
                          "params": {"reportName": "summary"},
                          "scheduleKind": "ONCE",
                          "oneTimeAt": "2026-12-21T11:00:00Z",
                          "timeZone": "UTC"
                        }
                        """);
        String onceId = JsonPath.read(once.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(
                        get("/api/jobs/{id}/schedule-preview", onceId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextRunTimes.length()").value(1))
                .andExpect(jsonPath("$.nextRunTimes[0]").value("2026-12-21T11:00:00Z"));
    }

    private Callable<Integer> updateAfterLatch(
            CountDownLatch start, String jobId, String token, String body) {
        return () -> {
            start.await();
            return mockMvc.perform(
                            put("/api/jobs/{id}", jobId)
                                    .header("Authorization", bearer(token))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
    }

    private AuthSession registerAndLogin(String email) throws Exception {
        MvcResult registration =
                mockMvc.perform(
                                post("/api/auth/register")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"email":"%s","password":"%s"}
                                                """
                                                        .formatted(email, PASSWORD)))
                        .andExpect(status().isCreated())
                        .andReturn();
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
        assertTrue(registration.getResponse().getContentAsString().contains("USER"));
        return new AuthSession(token, user.getId());
    }

    private MvcResult createJob(String token, String body) throws Exception {
        return mockMvc.perform(
                        post("/api/jobs")
                                .header("Authorization", bearer(token))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isCreated())
                .andReturn();
    }

    private void expectValidationError(String token, String body, String field) throws Exception {
        mockMvc.perform(
                        post("/api/jobs")
                                .header("Authorization", bearer(token))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JOB_CONFIGURATION"))
                .andExpect(jsonPath("$.fieldErrors", hasKey(field)));
    }

    private static String reportManualJson(String name) {
        return """
               {"name":"%s","jobType":"REPORT","params":{"reportName":"summary"},"scheduleKind":"MANUAL","timeZone":"UTC"}
               """
                .formatted(name);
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
