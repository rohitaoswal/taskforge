package com.taskforge.api.job;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.core.validation.HostResolver;
import java.net.InetAddress;
import java.net.UnknownHostException;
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

@SpringBootTest
@AutoConfigureMockMvc
@Import(HttpSavePolicyIntegrationTest.PrivateResolverConfig.class)
class HttpSavePolicyIntegrationTest extends PostgresTestSupport {

    private static final String PASSWORD = "CorrectHorseBatteryStaple1";

    @Autowired
    private MockMvc mockMvc;

    private String token;

    @BeforeEach
    void authenticate() throws Exception {
        String email = "http-policy-" + UUID.randomUUID() + "@example.com";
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
    void rejectsClientSideValidationBypassesAtSaveTime() throws Exception {
        assertRejected("https://api.example.com/hook", "blocked address");
        assertRejected("https://unlisted.example.org/hook", "not allow-listed");
        assertRejected("ftp://api.example.com/hook", "http or https");
        assertRejected("https://user@api.example.com/hook", "embedded credentials");
        assertRejected("https://api.example.com:99999/hook", "port must be between 1 and 65535");
        assertRejected("http://169.254.169.254/latest/meta-data", "not allow-listed");
        assertRejected("http://example.com/latest/meta-data", "blocked address");
        assertRejected("https://api.example.com/hook", "blocked address");
    }

    private void assertRejected(String url, String messagePart) throws Exception {
        String body =
                """
                {"name":"policy-%s","jobType":"HTTP","params":{"url":"%s"},"scheduleKind":"MANUAL","timeZone":"UTC"}
                """
                        .formatted(UUID.randomUUID(), url);
        mockMvc.perform(
                        post("/api/jobs")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors['params.url']", containsString(messagePart)));
    }

    @TestConfiguration
    static class PrivateResolverConfig {

        @Bean
        @Primary
        HostResolver privateTestHostResolver() {
            return host -> {
                if ("api.example.com".equals(host)) {
                    return List.of(InetAddress.getByName("127.0.0.1"));
                }
                if ("example.com".equals(host)) {
                    return List.of(InetAddress.getByName("169.254.169.254"));
                }
                throw new UnknownHostException(host);
            };
        }
    }
}
