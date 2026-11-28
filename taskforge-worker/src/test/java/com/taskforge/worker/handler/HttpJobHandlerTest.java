package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.HttpAllowListPolicy;
import com.taskforge.core.validation.JobConfigurationValidator;
import com.taskforge.worker.execution.BufferedJobLogger;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpJobHandlerTest {

    private static HttpServer server;
    private static int port;
    private static final AtomicInteger okHits = new AtomicInteger();
    private static final AtomicReference<String> lastMethod = new AtomicReference<>();
    private static final AtomicReference<String> lastBody = new AtomicReference<>();
    private static final AtomicReference<String> lastCustomHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
    private static final AtomicReference<String> lastJobIdHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastAttemptHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private static final ConcurrentLinkedQueue<String> idempotencyKeys =
            new ConcurrentLinkedQueue<>();

    private HttpJobHandler handler;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> respondOk(exchange));
        server.createContext("/fail", exchange -> respond(exchange, 503, "unavailable"));
        server.createContext("/too-many", exchange -> respond(exchange, 429, "slow down"));
        server.createContext("/bad-request", exchange -> respond(exchange, 400, "invalid"));
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/ok");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/redirect-blocked",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://169.254.169.254/latest/meta-data");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/redirect-ftp",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "ftp://127.0.0.1/ok");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/redirect-to-second",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://second.test:" + port + "/echo-auth");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/redirect-same-host",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://first.test:" + port + "/echo-auth");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/echo-auth",
                exchange -> {
                    lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    respond(exchange, 200, "echoed");
                });
        server.createContext(
                "/chain",
                exchange -> {
                    int next = queryInt(exchange, "n", 0);
                    int max = queryInt(exchange, "max", 0);
                    if (next >= max) {
                        respond(exchange, 200, "chained");
                        return;
                    }
                    exchange.getResponseHeaders()
                            .add("Location", "/chain?n=" + (next + 1) + "&max=" + max);
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/slow",
                exchange -> {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                    respond(exchange, 200, "late");
                });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void reset() {
        handler = new HttpJobHandler(new HttpAllowListPolicy(List.of("127.0.0.1"), true));
        okHits.set(0);
        lastMethod.set(null);
        lastBody.set(null);
        lastCustomHeader.set(null);
        lastIdempotencyKey.set(null);
        lastJobIdHeader.set(null);
        lastAttemptHeader.set(null);
        lastAuthorization.set(null);
        idempotencyKeys.clear();
    }

    @Test
    void successfulGetReturnsStatusAndBody() throws Exception {
        JobExecutionContext context = context(url("/ok"), Map.of());

        JobExecutionResult result = handler.execute(context);

        assertEquals("HTTP 200", result.summary());
        assertEquals("hello", result.output());
        assertEquals(1, okHits.get());
        assertEquals(context.runId().toString(), lastIdempotencyKey.get());
        assertEquals(context.jobId().toString(), lastJobIdHeader.get());
        assertEquals("2", lastAttemptHeader.get());
    }

    @Test
    void postSendsBodyAndConfiguredHeaders() throws Exception {
        JobExecutionContext context =
                context(
                        url("/ok"),
                        Map.of(
                                "method", "POST",
                                "headers", Map.of("X-Custom", "yes"),
                                "body", "payload"));

        JobExecutionResult result = handler.execute(context);

        assertEquals("HTTP 200", result.summary());
        assertEquals("POST", lastMethod.get());
        assertEquals("payload", lastBody.get());
        assertEquals("yes", lastCustomHeader.get());
    }

    @Test
    void non2xxResponseFailsTheAttempt() {
        JobExecutionContext context = context(url("/fail"), Map.of());

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> handler.execute(context));

        assertTrue(exception.getMessage().contains("status 503"));
        assertTrue(exception.isRetryable());
    }

    @Test
    void classifies429AndOther4xxResponsesAsSpecified() {
        JobExecutionException tooMany =
                assertThrows(
                        JobExecutionException.class,
                        () -> handler.execute(context(url("/too-many"), Map.of())));
        JobExecutionException badRequest =
                assertThrows(
                        JobExecutionException.class,
                        () -> handler.execute(context(url("/bad-request"), Map.of())));

        assertTrue(tooMany.isRetryable(), "429 must be retryable");
        assertTrue(!badRequest.isRetryable(), "other 4xx responses must not be retryable");
    }

    @Test
    void slowResponseTimesOutWithinJobTimeout() {
        JobExecutionContext context = context(url("/slow"), Map.of(), 1);

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> handler.execute(context));

        assertTrue(exception.getMessage().contains("timed out"));
        assertTrue(exception.isRetryable());
    }

    @Test
    void connectionFailureFailsTheAttempt() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        JobExecutionContext context =
                context(
                        "http://127.0.0.1:" + closedPort + "/unreachable?token=world-secret",
                        Map.of());

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> handler.execute(context));

        assertTrue(exception.getMessage().contains("HTTP request failed"));
        assertTrue(exception.isRetryable());
    }

    @Test
    void hostNotAllowListedIsRejectedBeforeConnecting() {
        HttpJobHandler strictHandler = new HttpJobHandler(new HttpAllowListPolicy(List.of()));
        JobExecutionContext context = context(url("/ok"), Map.of());

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> strictHandler.execute(context));

        assertTrue(exception.getMessage().contains("not allow-listed"));
        assertTrue(!exception.isRetryable());
        assertEquals(0, okHits.get());
    }

    @Test
    void idempotencyKeyEqualsRunIdOnEveryRetryAttempt() throws Exception {
        UUID runId = UUID.randomUUID();
        JobExecutionContext first =
                context(
                        runId,
                        url("/ok"),
                        Map.of("headers", Map.of("Idempotency-Key", "caller-supplied")),
                        1);
        JobExecutionContext second = context(runId, url("/ok"), Map.of(), 2);

        handler.execute(first);
        handler.execute(second);

        assertEquals(List.of(runId.toString(), runId.toString()), List.copyOf(idempotencyKeys));
    }

    @Test
    void followsSameHostRedirect() throws Exception {
        JobExecutionResult result = handler.execute(context(url("/redirect"), Map.of()));

        assertEquals("HTTP 200", result.summary());
        assertEquals("hello", result.output());
        assertEquals(1, okHits.get());
    }

    @Test
    void followsUpToThreeRedirectsAndRejectsTheFourth() throws Exception {
        JobExecutionResult result = handler.execute(context(url("/chain?n=0&max=3"), Map.of()));
        assertEquals("HTTP 200", result.summary());
        assertEquals("chained", result.output());

        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class,
                        () -> handler.execute(context(url("/chain?n=0&max=4"), Map.of())));
        assertFalse(exception.isRetryable());
        assertTrue(exception.getMessage().contains("redirect limit"), exception.getMessage());
    }

    @Test
    void redirectToBlockedAddressFailsAsNonRetryableInBothModes() {
        HttpAllowListPolicy allowListMode =
                new HttpAllowListPolicy(
                        List.of("127.0.0.1", "169.254.169.254"),
                        true,
                        false,
                        host -> List.of(address("127.0.0.1")));
        HttpAllowListPolicy anyPublicHostMode =
                new HttpAllowListPolicy(List.of(), true, true, host -> List.of(address("127.0.0.1")));

        for (HttpAllowListPolicy policy : List.of(allowListMode, anyPublicHostMode)) {
            JobExecutionException exception =
                    assertThrows(
                            JobExecutionException.class,
                            () ->
                                    new HttpJobHandler(policy)
                                            .execute(context(url("/redirect-blocked"), Map.of())));
            assertFalse(exception.isRetryable());
            assertTrue(exception.getMessage().contains("blocked address"), exception.getMessage());
        }
    }

    @Test
    void redirectToNonHttpSchemeFailsAsNonRetryable() {
        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class,
                        () -> handler.execute(context(url("/redirect-ftp"), Map.of())));

        assertFalse(exception.isRetryable());
        assertTrue(exception.getMessage().contains("http or https"), exception.getMessage());
    }

    @Test
    void doesNotForwardAuthorizationAcrossHostsButKeepsItOnSameHost() throws Exception {
        HttpAllowListPolicy policy =
                new HttpAllowListPolicy(
                        List.of(), true, true, host -> List.of(address("127.0.0.1")));
        HttpJobHandler crossHostHandler = new HttpJobHandler(policy);
        Map<String, Object> authorizationHeader =
                Map.of("headers", Map.of("Authorization", "Bearer top-secret-token"));

        crossHostHandler.execute(
                context(
                        "http://first.test:" + port + "/redirect-to-second",
                        authorizationHeader));
        assertNull(lastAuthorization.get());

        crossHostHandler.execute(
                context(
                        "http://first.test:" + port + "/redirect-same-host",
                        authorizationHeader));
        assertEquals("Bearer top-secret-token", lastAuthorization.get());
    }

    @Test
    void dnsChangeAfterSaveIsRejectedBeforeConnecting() throws Exception {
        AtomicReference<InetAddress> resolved =
                new AtomicReference<>(InetAddress.getByName("93.184.216.34"));
        HttpAllowListPolicy policy =
                new HttpAllowListPolicy(
                        List.of("api.example.com"), false, host -> List.of(resolved.get()));
        JobConfigurationValidator validator = new JobConfigurationValidator(policy);
        validator.validate(
                JobType.HTTP,
                Map.of("url", "https://api.example.com/hook"),
                com.taskforge.core.model.ScheduleKind.MANUAL,
                null,
                null,
                "UTC",
                java.time.Instant.now(),
                true);
        resolved.set(InetAddress.getByName("127.0.0.1"));

        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class,
                        () -> new HttpJobHandler(policy).execute(context("https://api.example.com/hook", Map.of())));

        assertTrue(exception.getMessage().contains("blocked address"));
        assertFalse(exception.isRetryable());
    }

    @Test
    void unsupportedMethodFails() {
        JobExecutionContext context = context(url("/ok"), Map.of("method", "TRACE"));

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> handler.execute(context));

        assertTrue(exception.getMessage().contains("not supported"));
        assertTrue(!exception.isRetryable());
    }

    private static String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static int queryInt(HttpExchange exchange, String name, int defaultValue) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null) {
            return defaultValue;
        }
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && parts[0].equals(name)) {
                return Integer.parseInt(parts[1]);
            }
        }
        return defaultValue;
    }

    private static InetAddress address(String value) {
        try {
            return InetAddress.getByName(value);
        } catch (java.net.UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static JobExecutionContext context(String url, Map<String, Object> extraParams) {
        return context(url, extraParams, 5);
    }

    private static JobExecutionContext context(
            String url, Map<String, Object> extraParams, int timeoutSeconds) {
        return context(UUID.randomUUID(), url, extraParams, 2, timeoutSeconds);
    }

    private static JobExecutionContext context(
            UUID runId, String url, Map<String, Object> extraParams, int attemptNo) {
        return context(runId, url, extraParams, attemptNo, 5);
    }

    private static JobExecutionContext context(
            UUID runId,
            String url,
            Map<String, Object> extraParams,
            int attemptNo,
            int timeoutSeconds) {
        Map<String, Object> params = new java.util.LinkedHashMap<>(extraParams);
        params.put("url", url);
        return new JobExecutionContext(
                runId,
                UUID.randomUUID(),
                attemptNo,
                JobType.HTTP,
                params,
                timeoutSeconds,
                new BufferedJobLogger(Clock.systemUTC()));
    }

    private static void respondOk(HttpExchange exchange) throws IOException {
        okHits.incrementAndGet();
        lastMethod.set(exchange.getRequestMethod());
        lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        lastCustomHeader.set(exchange.getRequestHeaders().getFirst("X-Custom"));
        lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
        idempotencyKeys.add(String.valueOf(lastIdempotencyKey.get()));
        lastJobIdHeader.set(exchange.getRequestHeaders().getFirst("X-TaskForge-Job-Id"));
        lastAttemptHeader.set(exchange.getRequestHeaders().getFirst("X-TaskForge-Attempt-No"));
        respond(exchange, 200, "hello");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
