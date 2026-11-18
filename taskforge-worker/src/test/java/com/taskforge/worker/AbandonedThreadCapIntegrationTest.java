package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.time.ClockTimeSource;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.AbandonedThreadBudget;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.handler.JobHandlerRegistry;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import com.taskforge.worker.support.Await;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class AbandonedThreadCapIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;

    @Autowired private RunClaimer runClaimer;
    @Autowired private RunCompletion runCompletion;
    @Autowired private RunLeaseRenewer runLeaseRenewer;
    @Autowired private RunReaper runReaper;
    @Autowired private RunLogRepository runLogRepository;
    @Autowired private WorkerRegistry workerRegistry;
    @Autowired private JobRepository jobRepository;
    @Autowired private JobRunRepository jobRunRepository;
    @Autowired private AppUserRepository userRepository;
    @Autowired private SecretRedactor secretRedactor;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MutableClock clock;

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
                                        "abandoned-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void reachingAbandonedThreadCapStopsClaimsReportsUnhealthyAndRecoversOnRelease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobHandler hanging =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context) throws Exception {
                        entered.countDown();
                        while (release.getCount() > 0) {
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException ignored) {
                                // Deliberately ignore interruption to model an uninterruptible task.
                            }
                        }
                        return JobExecutionResult.of("late");
                    }
                };
        ClaimRegistry claimRegistry = new ClaimRegistry();
        AbandonedThreadBudget budget = new AbandonedThreadBudget(1);
        RunExecutionService executionService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(hanging)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        claimRegistry,
                        new ClockTimeSource(clock),
                        3600,
                        budget);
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
                        1,
                        "test",
                        Duration.ofSeconds(30));
        WorkerIdentity identity = new WorkerIdentity(UUID.randomUUID(), "abandoned-host", 42, "test");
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
                        new LeaseReaper(runReaper, workerRegistry, properties, new ClockTimeSource(clock)),
                        runClaimer,
                        executionService,
                        claimRegistry,
                        new ClockTimeSource(clock),
                        budget);
        Job job = createJob("abandoned-job", 1);
        JobRun timedOutRun =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 1, NOW));

        try {
            runtime.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Await.until(
                    "timed-out run and abandoned budget",
                    Duration.ofSeconds(10),
                    () ->
                            jobRunRepository.findById(timedOutRun.getId()).orElseThrow().getState()
                                            == RunState.DEAD
                                    && budget.abandonedCount() == 1);

            assertFalse(runtime.isAcceptingClaims());
            assertFalse(runtime.isHealthy());
            jobRunRepository.saveAndFlush(
                    JobRun.pendingManual(UUID.randomUUID(), job.getId(), 1, NOW));
            runtime.pollOnce();
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run WHERE state = 'PENDING'", Integer.class));

            release.countDown();
            Await.until("abandoned budget release", Duration.ofSeconds(5), () -> budget.abandonedCount() == 0);
            assertTrue(runtime.isAcceptingClaims());
            assertTrue(runtime.isHealthy());
        } finally {
            release.countDown();
            runtime.shutdown();
        }
    }

    @Test
    void threadsThatTimeOutAfterTheCapIsReachedAreStillCountedUntilTheyExit() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AtomicInteger invocation = new AtomicInteger();
        JobHandler hanging =
                new JobHandler() {
                    @Override
                    public boolean supports(JobType jobType) {
                        return jobType == JobType.HTTP;
                    }

                    @Override
                    public JobExecutionResult execute(JobExecutionContext context) throws Exception {
                        int number = invocation.incrementAndGet();
                        CountDownLatch release = number == 1 ? releaseFirst : releaseSecond;
                        entered.countDown();
                        while (release.getCount() > 0) {
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException ignored) {
                                // Deliberately ignore interruption to model an uninterruptible task.
                            }
                        }
                        return JobExecutionResult.of("late");
                    }
                };
        ClaimRegistry claimRegistry = new ClaimRegistry();
        AbandonedThreadBudget budget = new AbandonedThreadBudget(1);
        RunExecutionService executionService =
                new RunExecutionService(
                        new JobHandlerRegistry(List.of(hanging)),
                        runCompletion,
                        runLogRepository,
                        secretRedactor,
                        claimRegistry,
                        new ClockTimeSource(clock),
                        3600,
                        budget);
        WorkerProperties properties =
                new WorkerProperties(
                        true,
                        Duration.ofMillis(50),
                        2,
                        Duration.ofMillis(100),
                        2,
                        Duration.ofSeconds(1),
                        20,
                        3600,
                        1,
                        "test",
                        Duration.ofSeconds(30));
        WorkerIdentity identity = new WorkerIdentity(UUID.randomUUID(), "abandoned-host", 42, "test");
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
                        new LeaseReaper(runReaper, workerRegistry, properties, new ClockTimeSource(clock)),
                        runClaimer,
                        executionService,
                        claimRegistry,
                        new ClockTimeSource(clock),
                        budget);
        Job job = createJob("abandoned-beyond-cap", 1);
        jobRunRepository.saveAndFlush(
                JobRun.pendingManual(UUID.randomUUID(), job.getId(), 1, NOW));
        jobRunRepository.saveAndFlush(
                JobRun.pendingManual(UUID.randomUUID(), job.getId(), 1, NOW));
        try {
            runtime.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            Await.until(
                    "both timed-out runs and abandoned threads tracked",
                    Duration.ofSeconds(15),
                    () -> budget.abandonedCount() == 2);

            assertFalse(runtime.isAcceptingClaims());
            assertFalse(runtime.isHealthy());

            releaseFirst.countDown();
            Await.until("first abandoned thread release", Duration.ofSeconds(5), () -> budget.abandonedCount() == 1);
            assertFalse(
                    runtime.isAcceptingClaims(),
                    "worker must stay unhealthy while the second abandoned thread is still alive");

            releaseSecond.countDown();
            Await.until("second abandoned thread release", Duration.ofSeconds(5), () -> budget.abandonedCount() == 0);
            assertTrue(runtime.isAcceptingClaims());
            assertTrue(runtime.isHealthy());
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            runtime.shutdown();
        }
    }

    private Job createJob(String name, int maxAttempts) {
        return jobRepository.saveAndFlush(
                new Job(
                        UUID.randomUUID(),
                        name,
                        JobType.HTTP,
                        Map.of("url", "http://example.com/"),
                        ScheduleKind.MANUAL,
                        null,
                        null,
                        "UTC",
                        true,
                        maxAttempts,
                        1,
                        1,
                        null,
                        userId,
                        NOW));
    }
}
