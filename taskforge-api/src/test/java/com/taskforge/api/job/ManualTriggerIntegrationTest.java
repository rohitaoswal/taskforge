package com.taskforge.api.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@Import({ManualTriggerIntegrationTest.FixedClockConfig.class, TestHostResolverConfig.class})
class ManualTriggerIntegrationTest extends PostgresTestSupport {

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

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clearDatabase() {
        jobRunRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void manualTriggerCreatesSeparatePendingRunsWithoutChangingTheSchedule() throws Exception {
        AuthSession session = registerAndLogin("trigger@example.com");
        MvcResult created =
                createJob(
                        session.token(),
                        """
                        {
                          "name": "Manual Triggerable",
                          "jobType": "REPORT",
                          "params": {"reportName": "manual-summary"},
                          "scheduleKind": "CRON",
                          "cronExpression": "0 0 * * * *",
                          "timeZone": "UTC",
                          "maxAttempts": 4
                        }
                        """);
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        Job before = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();

        MvcResult first =
                mockMvc.perform(
                                post("/api/jobs/{id}/trigger", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.state").value("PENDING"))
                        .andExpect(jsonPath("$.triggerKind").value("MANUAL"))
                        .andExpect(jsonPath("$.attemptCount").value(0))
                        .andExpect(jsonPath("$.maxAttempts").value(4))
                        .andReturn();
        String firstBody = first.getResponse().getContentAsString();
        String firstRunId = JsonPath.read(firstBody, "$.id");
        assertNull(JsonPath.read(firstBody, "$.scheduledFor"));
        assertEquals("2026-12-21T10:00:00Z", JsonPath.read(firstBody, "$.nextAttemptAt"));

        JobRun stored = jobRunRepository.findById(UUID.fromString(firstRunId)).orElseThrow();
        assertEquals(UUID.fromString(jobId), stored.getJobId());
        assertEquals(TriggerKind.MANUAL, stored.getTriggerKind());
        assertEquals(RunState.PENDING, stored.getState());
        assertEquals(0, stored.getAttemptCount());
        assertEquals(4, stored.getMaxAttempts());
        assertEquals(NOW, stored.getNextAttemptAt());
        assertNull(stored.getScheduledFor());
        assertNull(stored.getClaimedBy());
        assertNull(stored.getClaimToken());
        assertNull(stored.getLeaseExpiresAt());
        assertNull(stored.getStartedAt());
        assertNull(stored.getFinishedAt());

        Job after = jobRepository.findById(UUID.fromString(jobId)).orElseThrow();
        assertEquals(before.getNextRunAt(), after.getNextRunAt());
        assertEquals(before.getVersion(), after.getVersion());
        assertEquals(before.getUpdatedAt(), after.getUpdatedAt());

        MvcResult second =
                mockMvc.perform(
                                post("/api/jobs/{id}/trigger", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isAccepted())
                        .andReturn();
        String secondRunId = JsonPath.read(second.getResponse().getContentAsString(), "$.id");
        assertNotEquals(firstRunId, secondRunId);
        assertEquals(2, jobRunRepository.countByJobId(UUID.fromString(jobId)));
    }

    @Test
    void rejectsManualTriggersForDisabledAndSoftDeletedJobs() throws Exception {
        AuthSession session = registerAndLogin("trigger@example.com");
        MvcResult created = createJob(session.token(), manualReportJson("Unavailable Job"));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(
                        post("/api/jobs/{id}/disable", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk());
        mockMvc.perform(
                        post("/api/jobs/{id}/trigger", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_DISABLED"));
        assertEquals(0, jobRunRepository.countByJobId(UUID.fromString(jobId)));

        mockMvc.perform(
                        post("/api/jobs/{id}/enable", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isOk());
        mockMvc.perform(
                        delete("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNoContent());
        mockMvc.perform(
                        post("/api/jobs/{id}/trigger", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_DELETED"));

        assertEquals(0, jobRunRepository.countByJobId(UUID.fromString(jobId)));
        assertTrue(jobRepository.findById(UUID.fromString(jobId)).orElseThrow().getDeletedAt() != null);
    }

    @Test
    void preservesRunHistoryWhenTheJobIsEditedAndSoftDeleted() throws Exception {
        AuthSession session = registerAndLogin("history@example.com");
        MvcResult created = createJob(session.token(), manualReportJson("History Job"));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        UUID jobUuid = UUID.fromString(jobId);

        MvcResult triggered =
                mockMvc.perform(
                                post("/api/jobs/{id}/trigger", jobId)
                                        .header("Authorization", bearer(session.token())))
                        .andExpect(status().isAccepted())
                        .andReturn();
        String runId = JsonPath.read(triggered.getResponse().getContentAsString(), "$.id");
        UUID runUuid = UUID.fromString(runId);

        mockMvc.perform(
                        put("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(session.token()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "name": "Edited History Job",
                                          "jobType": "REPORT",
                                          "params": {"reportName": "changed"},
                                          "scheduleKind": "MANUAL",
                                          "timeZone": "UTC",
                                          "maxAttempts": 5,
                                          "version": 0
                                        }
                                        """))
                .andExpect(status().isOk());

        JobRun afterEdit = jobRunRepository.findById(runUuid).orElseThrow();
        assertEquals(jobUuid, afterEdit.getJobId());
        assertEquals(3, afterEdit.getMaxAttempts());
        assertEquals(RunState.PENDING, afterEdit.getState());

        mockMvc.perform(
                        delete("/api/jobs/{id}", jobId)
                                .header("Authorization", bearer(session.token())))
                .andExpect(status().isNoContent());

        JobRun afterDelete = jobRunRepository.findById(runUuid).orElseThrow();
        assertEquals(jobUuid, afterDelete.getJobId());
        assertEquals(RunState.PENDING, afterDelete.getState());
        assertEquals(1, jobRunRepository.countByJobId(jobUuid));
        assertTrue(jobRepository.findById(jobUuid).orElseThrow().getDeletedAt() != null);
    }

    @Test
    void manualTriggerWaitsForALockedJobAndRejectsAfterConcurrentDisable() throws Exception {
        assertTriggerWaitsForLockedMutation(
                "Disable Race",
                "JOB_DISABLED",
                (job, userId) -> job.disable(userId, NOW));
    }

    @Test
    void manualTriggerWaitsForALockedJobAndRejectsAfterConcurrentSoftDelete() throws Exception {
        assertTriggerWaitsForLockedMutation(
                "Delete Race",
                "JOB_DELETED",
                (job, userId) -> job.softDelete(userId, NOW));
    }

    private void assertTriggerWaitsForLockedMutation(
            String jobName, String expectedCode, JobMutation mutation) throws Exception {
        AuthSession session = registerAndLogin(jobName.replace(' ', '-') + "@example.com");
        MvcResult created = createJob(session.token(), manualReportJson(jobName));
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        UUID jobUuid = UUID.fromString(jobId);
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Void> locker =
                    executor.submit(
                            () -> {
                                transactionTemplate.executeWithoutResult(
                                        status -> {
                                            Job job = jobRepository.findByIdForUpdate(jobUuid).orElseThrow();
                                            rowLocked.countDown();
                                            try {
                                                if (!releaseLock.await(10, TimeUnit.SECONDS)) {
                                                    throw new IllegalStateException(
                                                            "Timed out waiting to release row lock");
                                                }
                                            } catch (InterruptedException exception) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(exception);
                                            }
                                            mutation.apply(job, session.userId());
                                            jobRepository.saveAndFlush(job);
                                        });
                                return null;
                            });
            assertTrue(rowLocked.await(5, TimeUnit.SECONDS));

            Future<MvcResult> triggerResult =
                    executor.submit(
                            () ->
                                    mockMvc.perform(
                                                    post("/api/jobs/{id}/trigger", jobId)
                                                            .header(
                                                                    "Authorization",
                                                                    bearer(session.token())))
                                            .andReturn());
            Thread.sleep(300);
            assertFalse(
                    triggerResult.isDone(),
                    "manual trigger must wait while the job row is locked");

            releaseLock.countDown();
            locker.get(10, TimeUnit.SECONDS);
            MvcResult result = triggerResult.get(10, TimeUnit.SECONDS);

            assertEquals(409, result.getResponse().getStatus());
            assertTrue(result.getResponse().getContentAsString().contains(expectedCode));
            assertEquals(0, jobRunRepository.countByJobId(jobUuid));
        } finally {
            releaseLock.countDown();
            executor.shutdownNow();
        }
    }

    private AuthSession registerAndLogin(String email) throws Exception {
        String normalizedEmail = email.toLowerCase(Locale.ROOT);
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"email":"%s","password":"%s"}
                                        """
                                                .formatted(normalizedEmail, PASSWORD)))
                .andExpect(status().isCreated());
        AppUser user = userRepository.findByUsername(normalizedEmail).orElseThrow();
        MvcResult login =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"email":"%s","password":"%s"}
                                                """
                                                        .formatted(normalizedEmail, PASSWORD)))
                        .andExpect(status().isOk())
                        .andReturn();
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.token");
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

    private static String manualReportJson(String name) {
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

    @FunctionalInterface
    private interface JobMutation {
        void apply(Job job, UUID userId);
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
