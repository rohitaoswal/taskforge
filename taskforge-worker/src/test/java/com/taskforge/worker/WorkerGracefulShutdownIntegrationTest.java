package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.model.Worker;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.repository.WorkerRepository;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.handler.JobHandlerRegistry;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import com.taskforge.worker.support.Await;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import com.taskforge.core.time.ClockTimeSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class WorkerGracefulShutdownIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunCompletion runCompletion;

    @Autowired
    private RunLeaseRenewer runLeaseRenewer;

    @Autowired
    private RunReaper runReaper;

    @Autowired
    private RunLogRepository runLogRepository;

    @Autowired
    private WorkerRegistry workerRegistry;

    @Autowired
    private WorkerRepository workerRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobRunRepository jobRunRepository;

    @Autowired
    private JobRunAttemptRepository attemptRepository;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private SecretRedactor secretRedactor;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MutableClock clock;

    private UUID userId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
        clock.set(NOW);
        userId =
                userRepository
                        .saveAndFlush(
                                new AppUser(
                                        UUID.randomUUID(),
                                        "shutdown-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void gracefulShutdownDrainsInFlightAttemptWhileRenewingLease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobHandler slowHandler =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context)
                            throws Exception {
                        entered.countDown();
                        if (!release.await(30, TimeUnit.SECONDS)) {
                            throw new JobExecutionException("slow handler was not released");
                        }
                        return new JobExecutionResult("slow done", "output");
                    }
                };
        ClaimRegistry claimRegistry = new ClaimRegistry();
        RunExecutionService executionService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(slowHandler)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        claimRegistry,
                        clock,
                        3600);
        WorkerProperties properties =
                new WorkerProperties(
                        true,
                        Duration.ofMillis(50),
                        1,
                        Duration.ofMillis(100),
                        2,
                        Duration.ofSeconds(1),
                        20,
                        3600,
                        10,
                        "test",
                        Duration.ofSeconds(30));
        WorkerIdentity identity =
                new WorkerIdentity(UUID.randomUUID(), "graceful-host", 42, "test");
        HeartbeatService heartbeatService =
                new HeartbeatService(
                        workerRegistry,
                        runLeaseRenewer,
                        claimRegistry,
                        identity,
                        properties,
                        new ClockTimeSource(clock));
        WorkerRuntime runtime =
                new WorkerRuntime(
                        properties,
                        identity,
                        workerRegistry,
                        heartbeatService,
                        new LeaseReaper(
                                runReaper,
                                workerRegistry,
                                properties,
                                new ClockTimeSource(clock)),
                        runClaimer,
                        executionService,
                        claimRegistry,
                        new ClockTimeSource(clock));

        Job job =
                jobRepository.saveAndFlush(
                        new Job(
                                UUID.randomUUID(),
                                "slow-job",
                                JobType.HTTP,
                                Map.of("url", "http://example.com/"),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                true,
                                2,
                                1,
                                5,
                                null,
                                userId,
                                NOW));
        JobRun pending =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 2, NOW));

        ExecutorService stopper = Executors.newSingleThreadExecutor();
        try {
            runtime.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            JobRun running = jobRunRepository.findById(pending.getId()).orElseThrow();
            assertEquals(RunState.RUNNING, running.getState());
            assertEquals(identity.workerId(), running.getClaimedBy());

            Future<?> stopFuture = stopper.submit(runtime::shutdown);
            Await.until(
                    "worker to stop accepting claims",
                    Duration.ofSeconds(5),
                    () -> !runtime.isAcceptingClaims());

            Instant later = NOW.plusSeconds(1);
            clock.set(later);
            Await.until(
                    "lease renewal during shutdown drain",
                    Duration.ofSeconds(5),
                    () ->
                            later.plusSeconds(2)
                                    .equals(
                                            jobRunRepository
                                                    .findById(pending.getId())
                                                    .orElseThrow()
                                                    .getLeaseExpiresAt()));

            assertFalse(stopFuture.isDone(), "shutdown must wait for the in-flight handler");
            release.countDown();
            stopFuture.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            stopper.shutdownNow();
            runtime.shutdown();
        }

        JobRun completed = jobRunRepository.findById(pending.getId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, completed.getState());
        assertEquals("slow done", completed.getResultSummary());
        assertEquals("output", completed.getResultOutput());
        assertEquals(1, completed.getAttemptCount());
        assertEquals(NOW.plusSeconds(1), completed.getFinishedAt());
        assertFalse(runtime.isRunning());
        assertFalse(runtime.isAcceptingClaims());

        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(pending.getId());
        assertEquals(1, attempts.size());
        assertEquals(AttemptStatus.SUCCEEDED, attempts.getFirst().getStatus());
        assertEquals(1, attempts.getFirst().getAttemptNo());
        assertTrue(
                runLogRepository.findByRunIdOrderByIdAsc(pending.getId()).stream()
                        .anyMatch(
                                log ->
                                        log.getMessage()
                                                .contains("Completed in 1000 ms: slow done")));

        Worker worker = workerRepository.findById(identity.workerId()).orElseThrow();
        assertNotNull(worker.getStoppedAt());
    }
}
