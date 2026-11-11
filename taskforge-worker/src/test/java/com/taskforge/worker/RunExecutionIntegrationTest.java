package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.LogLevel;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.execution.ActiveClaim;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.handler.JobHandlerRegistry;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
@TestPropertySource(
        properties = {
            "taskforge.http.allowed-hosts=127.0.0.1",
            "taskforge.http.allow-private-targets=true"
        })
class RunExecutionIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;
    private static final AtomicReference<String> lastMethod = new AtomicReference<>();
    private static final AtomicReference<String> lastBody = new AtomicReference<>();

    private static HttpServer server;
    private static int port;

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunExecutionService runExecutionService;

    @Autowired
    private RunCompletion runCompletion;

    @Autowired
    private WorkerRegistry workerRegistry;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobRunRepository jobRunRepository;

    @Autowired
    private JobRunAttemptRepository attemptRepository;

    @Autowired
    private RunLogRepository runLogRepository;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private SecretRedactor secretRedactor;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MutableClock clock;

    private UUID userId;

    @BeforeAll
    static void startTarget() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/ok",
                exchange -> {
                    lastMethod.set(exchange.getRequestMethod());
                    lastBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    respond(exchange, 200, "hello from target");
                });
        server.createContext("/fail", exchange -> respond(exchange, 503, "unavailable"));
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stopTarget() {
        server.stop(0);
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
        clock.set(NOW);
        lastMethod.set(null);
        lastBody.set(null);
        userId =
                userRepository
                        .saveAndFlush(
                                new AppUser(
                                        UUID.randomUUID(),
                                        "execution-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void successfulHttpRunCompletesSucceededAndWritesLogs() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("url", "http://127.0.0.1:" + port + "/ok?token=query-secret");
        params.put("method", "POST");
        params.put("headers", Map.of("Authorization", "Bearer header-secret"));
        params.put("body", "payload");
        Job job = createJob(JobType.HTTP, params, 5);
        ClaimedRun claim = claimOne(job);

        execute(claim);

        JobRun run = jobRunRepository.findById(claim.runId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, run.getState());
        assertEquals("HTTP 200", run.getResultSummary());
        assertEquals("hello from target", run.getResultOutput());
        assertEquals(NOW, run.getFinishedAt());
        assertNull(run.getErrorMessage());
        assertEquals("POST", lastMethod.get());
        assertEquals("payload", lastBody.get());

        JobRunAttempt attempt = attemptRepository.findById(claim.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.SUCCEEDED, attempt.getStatus());

        List<RunLog> logs = runLogRepository.findByRunIdOrderByIdAsc(claim.runId());
        assertFalse(logs.isEmpty());
        String combined =
                logs.stream().map(RunLog::getMessage).collect(Collectors.joining("\n"));
        assertTrue(combined.contains("Sending POST http://127.0.0.1:" + port + "/ok"));
        assertTrue(combined.contains("Received HTTP 200"));
        assertTrue(combined.contains("Completed in 0 ms"));
        assertFalse(combined.contains("query-secret"));
        assertFalse(combined.contains("header-secret"));
        assertTrue(logs.stream().allMatch(log -> log.getAttemptId().equals(claim.attemptId())));
    }

    @Test
    void retryableNon2xxHttpRunMarksAttemptFailedAndWaitsForRetry() {
        Job job =
                createJob(
                        JobType.HTTP,
                        Map.of("url", "http://127.0.0.1:" + port + "/fail"),
                        5);
        ClaimedRun claim = claimOne(job);

        execute(claim);

        JobRun run = jobRunRepository.findById(claim.runId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, run.getState());
        assertTrue(run.getErrorMessage().contains("status 503"));
        assertEquals(NOW.plusSeconds(1), run.getNextAttemptAt());
        assertNull(run.getFinishedAt());
        JobRunAttempt attempt = attemptRepository.findById(claim.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.FAILED, attempt.getStatus());
        assertTrue(attempt.getErrorMessage().contains("status 503"));
        assertNotNull(attempt.getFinishedAt());

        List<RunLog> logs = runLogRepository.findByRunIdOrderByIdAsc(claim.runId());
        assertTrue(
                logs.stream()
                        .anyMatch(
                                log ->
                                        log.getLevel() == LogLevel.ERROR
                                                && log.getMessage().contains("Failed in 0 ms")));
    }

    @Test
    void emailAndReportHandlersRejectInvalidConfigurationWithoutRetry() {
        Job emailJob =
                createJob(
                        JobType.EMAIL,
                        Map.of("subject", "s", "body", "b"),
                        5);
        ClaimedRun emailClaim = claimOne(emailJob);
        execute(emailClaim);
        JobRun emailRun = jobRunRepository.findById(emailClaim.runId()).orElseThrow();
        assertEquals(RunState.DEAD, emailRun.getState());
        assertTrue(emailRun.getErrorMessage().contains("to is required"));

        Job reportJob =
                createJob(JobType.REPORT, Map.of("reportName", "not-a-report"), 5);
        ClaimedRun reportClaim = claimOne(reportJob);
        execute(reportClaim);
        JobRun reportRun = jobRunRepository.findById(reportClaim.runId()).orElseThrow();
        assertEquals(RunState.DEAD, reportRun.getState());
        assertTrue(reportRun.getErrorMessage().contains("not supported"));
    }

    @Test
    void reportOutputIsByteIdenticalAcrossTwoExecutions() {
        Job reportJob = createJob(JobType.REPORT, Map.of("reportName", "jobs-summary"), 5);
        ClaimedRun firstClaim = claimOne(reportJob);
        execute(firstClaim);
        JobRun firstRun = jobRunRepository.findById(firstClaim.runId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, firstRun.getState());

        ClaimedRun secondClaim = claimOne(reportJob);
        execute(secondClaim);
        JobRun secondRun = jobRunRepository.findById(secondClaim.runId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, secondRun.getState());

        assertEquals(firstRun.getResultOutput(), secondRun.getResultOutput());
        assertTrue(firstRun.getResultOutput().startsWith("job_id,name,job_type"));
    }

    @Test
    void secretsAreRedactedFromLogsErrorsAndResults() {
        JobHandler handler =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context)
                            throws Exception {
                        context.logger().info("Authorization: Bearer abc123secret");
                        context.logger().warn("password=hunter2");
                        context.logger()
                                .error(
                                        "https://user:pa55word@example.com/p?token=querysecret");
                        if (context.params().containsKey("fail")) {
                            throw JobExecutionException.nonRetryable(
                                    "api_key=xyzsecret rejected");
                        }
                        return new JobExecutionResult(
                                "Authorization: Bearer sumsecret", "token=outsecret");
                    }
                };
        RunExecutionService customService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(handler)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        new ClaimRegistry(),
                        clock,
                        3600);

        Job successJob = createJob(JobType.HTTP, Map.of("url", "http://example.com"), 5);
        ClaimedRun successClaim = claimOne(successJob);
        customService.execute(successClaim, new ActiveClaim(successClaim, NOW));

        JobRun successRun = jobRunRepository.findById(successClaim.runId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, successRun.getState());
        assertEquals("token=[REDACTED]", successRun.getResultOutput());
        assertFalse(successRun.getResultSummary().contains("sumsecret"));
        assertTrue(successRun.getResultSummary().contains("[REDACTED]"));
        String successLogs = logText(successClaim.runId());
        assertTrue(successLogs.contains("[REDACTED]"));
        assertFalse(successLogs.contains("abc123secret"));
        assertFalse(successLogs.contains("hunter2"));
        assertFalse(successLogs.contains("pa55word"));
        assertFalse(successLogs.contains("querysecret"));

        Job failureJob =
                createJob(JobType.HTTP, Map.of("url", "http://example.com", "fail", "true"), 5);
        ClaimedRun failureClaim = claimOne(failureJob);
        customService.execute(failureClaim, new ActiveClaim(failureClaim, NOW));
        JobRun failureRun = jobRunRepository.findById(failureClaim.runId()).orElseThrow();
        assertEquals(RunState.DEAD, failureRun.getState());
        assertTrue(failureRun.getErrorMessage().contains("[REDACTED]"));
        assertFalse(failureRun.getErrorMessage().contains("xyzsecret"));
        assertFalse(logText(failureClaim.runId()).contains("xyzsecret"));
    }

    @Test
    void oversizedOutputFailsAttempt() {
        JobHandler handler =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context) {
                        return new JobExecutionResult("huge", "a".repeat(1024 * 1024 + 1));
                    }
                };
        RunExecutionService customService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(handler)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        new ClaimRegistry(),
                        clock,
                        3600);
        Job job = createJob(JobType.HTTP, Map.of("url", "http://example.com"), 5);
        ClaimedRun claim = claimOne(job);

        customService.execute(claim, new ActiveClaim(claim, NOW));

        JobRun run = jobRunRepository.findById(claim.runId()).orElseThrow();
        assertEquals(RunState.DEAD, run.getState());
        assertTrue(run.getErrorMessage().contains("1 MiB"));
        assertNull(run.getResultOutput());
    }

    @Test
    void longLogMessagesAreTruncatedToSixteenKiBOfUtf8() {
        JobHandler handler =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context) {
                        context.logger().info("x".repeat(20000));
                        return JobExecutionResult.of("done");
                    }
                };
        RunExecutionService customService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(handler)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        new ClaimRegistry(),
                        clock,
                        3600);
        Job job = createJob(JobType.HTTP, Map.of("url", "http://example.com"), 5);
        ClaimedRun claim = claimOne(job);

        customService.execute(claim, new ActiveClaim(claim, NOW));

        List<RunLog> logs = runLogRepository.findByRunIdOrderByIdAsc(claim.runId());
        RunLog longLine =
                logs.stream().filter(log -> log.getMessage().startsWith("xxx")).findFirst().orElseThrow();
        assertTrue(longLine.getMessage().getBytes(StandardCharsets.UTF_8).length <= 16 * 1024);
        assertTrue(longLine.getMessage().endsWith("..."));
        assertEquals(16 * 1024, longLine.getMessage().getBytes(StandardCharsets.UTF_8).length);
    }

    private void execute(ClaimedRun claim) {
        runExecutionService.execute(claim, new ActiveClaim(claim, NOW));
    }

    private ClaimedRun claimOne(Job job) {
        jobRunRepository.saveAndFlush(
                JobRun.pendingManual(UUID.randomUUID(), job.getId(), job.getMaxAttempts(), NOW));
        UUID workerId = UUID.randomUUID();
        workerRegistry.register(workerId, "test-host", 1, "test", NOW);
        return runClaimer.claim(workerId, 1, java.time.Duration.ofSeconds(30), NOW).getFirst();
    }

    private String logText(UUID runId) {
        return runLogRepository.findByRunIdOrderByIdAsc(runId).stream()
                .map(RunLog::getMessage)
                .collect(Collectors.joining("\n"));
    }

    private Job createJob(JobType type, Map<String, Object> params, int timeoutSeconds) {
        Job job =
                new Job(
                        UUID.randomUUID(),
                        "execution-test-job-" + UUID.randomUUID(),
                        type,
                        params,
                        ScheduleKind.MANUAL,
                        null,
                        null,
                        "UTC",
                        true,
                        2,
                        1,
                        timeoutSeconds,
                        null,
                        userId,
                        NOW);
        return jobRepository.saveAndFlush(job);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
