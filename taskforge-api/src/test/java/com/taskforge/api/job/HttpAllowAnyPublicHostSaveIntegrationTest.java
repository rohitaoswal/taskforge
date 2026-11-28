package com.taskforge.api.job;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.core.validation.HostResolver;
import java.net.InetAddress;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "taskforge.http.allow-any-public-host=true")
@AutoConfigureMockMvc
@Import(HttpAllowAnyPublicHostSaveIntegrationTest.PublicResolverConfig.class)
class HttpAllowAnyPublicHostSaveIntegrationTest extends PostgresTestSupport {

    private static final String PASSWORD = "CorrectHorseBatteryStaple1";

    @Autowired
    private MockMvc mockMvc;

    private String token;

    @BeforeEach
    void authenticate() throws Exception {
        String email = "http-any-public-" + UUID.randomUUID() + "@example.com";
        mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"email\":\"%s\",\"password\":\"%s\"}"
                                                .formatted(email, PASSWORD)))
                .andExpect(status().isCreated());
        MvcResult login =
                mockMvc.perform(
                                post("/api/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"email\":\"%s\",\"password\":\"%s\"}"
                                                        .formatted(email, PASSWORD)))
                        .andExpect(status().isOk())
                        .andReturn();
        token = JsonPath.read(login.getResponse().getContentAsString(), "$.token");
    }

    @Test
    void acceptsAnArbitraryPublicHostWhenTheFlagIsEnabled() throws Exception {
        createJob("https://arbitrary.example.net/hook").andExpect(status().isCreated());
    }

    @Test
    void stillRejectsPrivateAndMetadataAddressesWhenTheFlagIsEnabled() throws Exception {
        createJob("http://10.0.0.5/hook")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors['params.url']", containsString("blocked address")));
        createJob("http://169.254.169.254/latest/meta-data")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors['params.url']", containsString("blocked address")));
        createJob("http://127.0.0.1/hook")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors['params.url']", containsString("blocked address")));
    }

    private org.springframework.test.web.servlet.ResultActions createJob(String url)
            throws Exception {
        String body =
                """
                {"name":"any-public-%s","jobType":"HTTP","params":{"url":"%s"},"scheduleKind":"MANUAL","timeZone":"UTC"}
                """
                        .formatted(UUID.randomUUID(), url);
        return mockMvc.perform(
                post("/api/jobs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    @TestConfiguration
    static class PublicResolverConfig {

        @Bean
        @Primary
        HostResolver publicTestHostResolver() {
            return host -> List.of(InetAddress.getByName("93.184.216.34"));
        }
    }
}
