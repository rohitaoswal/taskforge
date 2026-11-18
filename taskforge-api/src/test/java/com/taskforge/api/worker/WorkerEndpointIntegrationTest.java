package com.taskforge.api.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
@Import({WorkerEndpointIntegrationTest.FixedClockConfig.class, TestHostResolverConfig.class})
class WorkerEndpointIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    @Autowired private MockMvc mockMvc;
    @Autowired private AppUserRepository userRepository;
    @Autowired private JobRepository jobRepository;
    @Autowired private JobRunRepository jobRunRepository;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/workers")).andExpect(status().isUnauthorized());
    }

    @Test
    void listsLiveStaleAndStoppedWorkersWithRunningCountsAndDerivesStatusFromInjectedClock()
            throws Exception {
        String token = registerAndLogin();
        UUID live = insertWorker("live-host", NOW.minusSeconds(29), null);
        UUID boundary = insertWorker("boundary-host", NOW.minusSeconds(30), null);
        UUID stale = insertWorker("stale-host", NOW.minusSeconds(31), null);
        UUID stopped = insertWorker("stopped-host", NOW.minusSeconds(1), NOW);
        UUID jobId = insertJob();
        insertRunningRun(jobId, live);
        insertRunningRun(jobId, live);
        insertRunningRun(jobId, stale);

        MvcResult result =
                mockMvc.perform(
                                get("/api/workers")
                                        .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.totalElements").value(4))
                        .andExpect(jsonPath("$.content.length()").value(4))
                        .andReturn();
        String body = result.getResponse().getContentAsString();
        List<String> hostnames = JsonPath.read(body, "$.content[*].hostname");
        List<String> statuses = JsonPath.read(body, "$.content[*].status");
        List<Integer> counts = JsonPath.read(body, "$.content[*].currentRunCount");
        assertEquals(4, hostnames.size());
        assertEquals(List.of("stopped-host", "live-host", "boundary-host", "stale-host"), hostnames);
        assertEquals(List.of("STOPPED", "LIVE", "LIVE", "STALE"), statuses);
        assertEquals(List.of(0, 2, 0, 1), counts);
    }

    @Test
    void capsPageSizeAtOneHundredAndReturnsStandardPagingShape() throws Exception {
        String token = registerAndLogin();
        for (int index = 0; index < 105; index++) {
            insertWorker("worker-" + index, NOW.minusSeconds(index), null);
        }

        mockMvc.perform(
                        get("/api/workers")
                                .param("size", "1000")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.totalElements").value(105))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(100));
    }

    @Test
    void pagesWorkersBeforeAggregatingRunningCounts() throws Exception {
        String token = registerAndLogin();
        UUID newest = insertWorker("newest-host", NOW, null);
        UUID middle = insertWorker("middle-host", NOW.minusSeconds(1), null);
        insertWorker("oldest-host", NOW.minusSeconds(2), null);
        UUID jobId = insertJob();
        insertRunningRun(jobId, newest);
        insertRunningRun(jobId, middle);

        mockMvc.perform(
                        get("/api/workers")
                                .param("page", "1")
                                .param("size", "1")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].hostname").value("middle-host"))
                .andExpect(jsonPath("$.content[0].currentRunCount").value(1));
    }

    private String registerAndLogin() throws Exception {
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"email":"workers@example.com","password":"CorrectHorseBatteryStaple1"}
                                        """))
                .andExpect(status().isCreated());
        MvcResult result =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"email":"workers@example.com","password":"CorrectHorseBatteryStaple1"}
                                                """))
                        .andExpect(status().isOk())
                        .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }

    private UUID insertWorker(String hostname, Instant heartbeat, Instant stopped) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO worker (worker_id, hostname, pid, version, started_at, last_heartbeat_at, stopped_at)
                VALUES (?, ?, 100, 'test', ?, ?, ?)
                """,
                id,
                hostname,
                timestamp(NOW.minusSeconds(60)),
                timestamp(heartbeat),
                timestamp(stopped));
        return id;
    }

    private UUID insertJob() {
        AppUser user = userRepository.findAll().getFirst();
        Job job =
                jobRepository.saveAndFlush(
                        new Job(
                                UUID.randomUUID(),
                                "worker-endpoint-job",
                                JobType.HTTP,
                                java.util.Map.of("url", "http://example.com/"),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                true,
                                1,
                                1,
                                5,
                                null,
                                user.getId(),
                                NOW));
        return job.getId();
    }

    private void insertRunningRun(UUID jobId, UUID workerId) {
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, scheduled_for, state, attempt_count, max_attempts,
                    next_attempt_at, claimed_by, claim_token, lease_expires_at, started_at,
                    finished_at, created_at, updated_at
                ) VALUES (?, ?, 'MANUAL', NULL, 'RUNNING', 1, 1, NULL, ?, ?, ?, ?, NULL, ?, ?)
                """,
                UUID.randomUUID(),
                jobId,
                workerId,
                UUID.randomUUID(),
                timestamp(NOW.plusSeconds(30)),
                timestamp(NOW),
                timestamp(NOW),
                timestamp(NOW));
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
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
