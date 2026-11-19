package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.model.JobType;
import com.taskforge.worker.config.MailProperties;
import com.taskforge.worker.execution.BufferedJobLogger;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;

class EmailMailpitIntegrationTest {

    private static final GenericContainer<?> MAILPIT =
            new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.28.0"))
                    .withExposedPorts(1025, 8025)
                    .withEnv("MP_SMTP_AUTH_ACCEPT_ANY", "1")
                    .withEnv("MP_SMTP_AUTH_ALLOW_INSECURE", "1")
                    .withStartupTimeout(Duration.ofSeconds(60))
                    .waitingFor(
                            new WaitAllStrategy()
                                    .withStrategy(Wait.forHttp("/api/v1/info").forPort(8025))
                                    .withStrategy(Wait.forListeningPorts(1025)));
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Duration RETRY_WINDOW = Duration.ofSeconds(10);
    private static final Duration RETRY_DELAY = Duration.ofMillis(100);

    @BeforeAll
    static void startMailpit() {
        MAILPIT.start();
        sendWithRetry(
                HttpRequest.newBuilder(mailpitUri("/api/v1/info"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.discarding());
    }

    @AfterAll
    static void stopMailpit() {
        MAILPIT.stop();
    }

    @BeforeEach
    void clearMailpit() throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(mailpitUri("/api/v1/messages"))
                        .DELETE()
                        .timeout(Duration.ofSeconds(3))
                        .build();
        sendWithRetry(request, HttpResponse.BodyHandlers.discarding());
    }

    @Test
    void emailAttemptSendsExactlyOneMessageAndNeverLogsSmtpCredentials() throws Exception {
        String username = "smtp-user-secret";
        String password = "smtp-password-secret";
        EmailJobHandler handler = new EmailJobHandler(properties(username, password));
        UUID runId = UUID.randomUUID();
        BufferedJobLogger logger = new BufferedJobLogger(Clock.systemUTC());
        JobExecutionContext context =
                context(
                        runId,
                        Map.of(
                                "to", "alice@example.com",
                                "subject", "TaskForge Mailpit subject",
                                "body", "Plain text body"),
                        logger);

        JobExecutionResult result = handler.execute(context);

        assertEquals("Email accepted by SMTP server", result.summary());
        awaitMessageCount(1);
        String messages = messagesJson();
        assertTrue(messages.contains("\"Address\":\"alice@example.com\""), messages);
        assertTrue(messages.contains("\"Subject\":\"TaskForge Mailpit subject\""), messages);
        String logs =
                logger.snapshot().stream()
                        .map(entry -> entry.message())
                        .collect(Collectors.joining("\n"));
        assertFalse(logs.contains(username));
        assertFalse(logs.contains(password));
        assertFalse(logs.contains("Plain text body"));
    }

    @Test
    void retryAfterCrashCanSendDuplicateEmailBecauseSmtpIsAtLeastOnce() throws Exception {
        EmailJobHandler handler = new EmailJobHandler(properties("", ""));
        UUID runId = UUID.randomUUID();
        Map<String, Object> params =
                Map.of(
                        "to", "bob@example.com",
                        "subject", "Duplicate delivery is possible",
                        "body", "The same run can be attempted twice after a crash");

        handler.execute(context(runId, params, new BufferedJobLogger(Clock.systemUTC())));
        handler.execute(context(runId, params, new BufferedJobLogger(Clock.systemUTC())));

        awaitMessageCount(2);
        assertEquals(2, messageCount());
    }

    private static MailProperties properties(String username, String password) {
        return new MailProperties(
                "127.0.0.1",
                MAILPIT.getMappedPort(1025),
                username,
                password,
                "taskforge@example.com",
                2000,
                2000,
                2000,
                10,
                100_000);
    }

    private static JobExecutionContext context(
            UUID runId, Map<String, Object> params, BufferedJobLogger logger) {
        return new JobExecutionContext(
                runId, UUID.randomUUID(), 1, JobType.EMAIL, params, 10, logger);
    }

    private static void awaitMessageCount(int expected) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (messageCount() == expected) {
                    return;
                }
                Thread.sleep(20);
            } catch (Exception exception) {
                throw new AssertionError("Could not read Mailpit messages", exception);
            }
        }
        throw new AssertionError(
                "Timed out waiting for " + expected + " Mailpit message(s); found " + messageCount());
    }

    private static int messageCount() {
        try {
            String body = messagesJson();
            int marker = body.indexOf("\"total\"");
            if (marker < 0) {
                return -1;
            }
            int colon = body.indexOf(':', marker);
            int end = colon + 1;
            while (end < body.length() && Character.isWhitespace(body.charAt(end))) {
                end++;
            }
            int digits = end;
            while (digits < body.length() && Character.isDigit(body.charAt(digits))) {
                digits++;
            }
            return digits == end ? -1 : Integer.parseInt(body.substring(end, digits));
        } catch (Exception exception) {
            return -1;
        }
    }

    private static String messagesJson() throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(mailpitUri("/api/v1/messages"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
        return sendWithRetry(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private static <T> HttpResponse<T> sendWithRetry(
            HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        long deadline = System.nanoTime() + RETRY_WINDOW.toNanos();
        RuntimeException lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<T> response = HTTP.send(request, handler);
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return response;
                }
                lastFailure =
                        new IllegalStateException(
                                "Mailpit returned HTTP " + response.statusCode());
            } catch (IOException exception) {
                lastFailure = new IllegalStateException("Mailpit request failed", exception);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for Mailpit", exception);
            }
            try {
                Thread.sleep(RETRY_DELAY.toMillis());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for Mailpit", exception);
            }
        }
        throw new IllegalStateException(
                "Mailpit did not accept requests within " + RETRY_WINDOW, lastFailure);
    }

    private static URI mailpitUri(String path) {
        return URI.create("http://127.0.0.1:" + MAILPIT.getMappedPort(8025) + path);
    }
}
