package com.taskforge.api.worker;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "taskforge.worker.heartbeat-stale-after=5m")
@AutoConfigureMockMvc
class WorkerSharedStalenessIntegrationTest extends PostgresTestSupport {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Clock clock;

    @BeforeEach
    void clearWorkers() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM worker");
    }

    @Test
    void apiUsesTheSharedConfiguredHeartbeatStaleness() throws Exception {
        String token = registerAndLogin();
        Instant now = clock.instant();
        insertWorker("stale-host", now.minus(Duration.ofMinutes(6)));
        insertWorker("live-host", now.minus(Duration.ofMinutes(1)));

        mockMvc.perform(
                        get("/api/workers")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].hostname").value("live-host"))
                .andExpect(jsonPath("$.content[0].status").value("LIVE"))
                .andExpect(jsonPath("$.content[1].hostname").value("stale-host"))
                .andExpect(jsonPath("$.content[1].status").value("STALE"));
    }

    private String registerAndLogin() throws Exception {
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"email":"shared-stale@example.com","password":"CorrectHorseBatteryStaple1"}
                                        """))
                .andExpect(status().isCreated());
        MvcResult result =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"email":"shared-stale@example.com","password":"CorrectHorseBatteryStaple1"}
                                                """))
                        .andExpect(status().isOk())
                        .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }

    private void insertWorker(String hostname, Instant heartbeat) {
        jdbc.update(
                """
                INSERT INTO worker (worker_id, hostname, pid, version, started_at, last_heartbeat_at)
                VALUES (?, ?, 100, 'test', ?, ?)
                """,
                UUID.randomUUID(),
                hostname,
                OffsetDateTime.ofInstant(heartbeat.minusSeconds(60), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(heartbeat, ZoneOffset.UTC));
    }
}
