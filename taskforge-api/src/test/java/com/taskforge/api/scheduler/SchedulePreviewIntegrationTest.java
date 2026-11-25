package com.taskforge.api.scheduler;

import static org.hamcrest.Matchers.hasKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
@Import(SchedulePreviewIntegrationTest.FixedClockConfig.class)
class SchedulePreviewIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
    private static final String PASSWORD = "PreviewPassword123";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returnsUtcAndLocalInstantsWithDefaultAndCappedCounts() throws Exception {
        String token = registerAndLogin("preview-endpoint@example.com");

        mockMvc.perform(
                        get("/api/schedules/preview")
                                .param("cron", "0 0 12 * * *")
                                .param("timeZone", "America/New_York")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timeZone").value("America/New_York"))
                .andExpect(jsonPath("$.nextRunTimes.length()").value(5))
                .andExpect(jsonPath("$.nextRunTimes[0].utc").value("2026-12-21T17:00:00Z"))
                .andExpect(
                        jsonPath("$.nextRunTimes[0].local")
                                .value("2026-12-21T12:00:00-05:00"));

        mockMvc.perform(
                        get("/api/schedules/preview")
                                .param("cron", "0 0 * * * *")
                                .param("timeZone", "UTC")
                                .param("count", "25")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextRunTimes.length()").value(20));
    }

    @Test
    void rejectsInvalidInputWithTheStandardErrorAndRequiresAuthentication() throws Exception {
        String token = registerAndLogin("preview-errors@example.com");

        mockMvc.perform(get("/api/schedules/preview"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(
                        get("/api/schedules/preview")
                                .param("cron", "not-a-cron")
                                .param("timeZone", "Mars/Olympus")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JOB_CONFIGURATION"))
                .andExpect(jsonPath("$.fieldErrors", hasKey("cronExpression")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("timeZone")));

        mockMvc.perform(
                        get("/api/schedules/preview")
                                .param("cron", "0 0 * * * *")
                                .param("timeZone", "UTC")
                                .param("count", "0")
                                .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PREVIEW_COUNT"));
    }

    private String registerAndLogin(String email) throws Exception {
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"email":"%s","password":"%s"}
                                        """
                                                .formatted(email, PASSWORD)))
                .andExpect(status().isCreated());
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
        return JsonPath.read(login.getResponse().getContentAsString(), "$.token");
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
