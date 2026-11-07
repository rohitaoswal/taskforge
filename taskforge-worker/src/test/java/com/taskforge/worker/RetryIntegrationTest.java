package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.taskforge.core.model.Role;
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
import com.taskforge.worker.support.Await;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class RetryIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    private RunClaimer runClaimer;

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
                                        "retry-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void alwaysFailingJobEndsDeadAfterThreeAttemptsWithFormulaBackoff() {
        Job job = createJob(3, 10, 5);
        JobRun run =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 3, NOW));
        UUID workerId = registerWorker();
        JobHandler failing = failingHandler(new JobExecutionException("always fails"));

        ClaimedRun first = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        execute(first, failing);
        JobRun afterFirst = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, afterFirst.getState());
        assertEquals(NOW.plusSeconds(10), afterFirst.getNextAttemptAt());
        assertNull(afterFirst.getFinishedAt());

        clock.set(NOW.plusSeconds(10));
        ClaimedRun second =
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        execute(second, failing);
        JobRun afterSecond = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, afterSecond.getState());
        assertEquals(NOW.plusSeconds(30), afterSecond.getNextAttemptAt());
        assertNull(afterSecond.getFinishedAt());

        clock.set(NOW.plusSeconds(30));
        ClaimedRun third =
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        execute(third, failing);
        JobRun afterThird = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.DEAD, afterThird.getState());
        assertEquals(3, afterThird.getAttemptCount());
        assertNull(afterThird.getNextAttemptAt());
        assertEquals(NOW.plusSeconds(30), afterThird.getFinishedAt());
        assertEquals(
                Duration.ofSeconds(10),
                Duration.between(NOW, afterFirst.getNextAttemptAt()));

        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId());
        assertEquals(3, attempts.size());
        assertEquals(List.of(1, 2, 3), attempts.stream().map(JobRunAttempt::getAttemptNo).toList());
        assertTrue(
                attempts.stream().allMatch(attempt -> attempt.getStatus() == AttemptStatus.FAILED));
        assertEquals(NOW, attempts.get(0).getFinishedAt());
        assertEquals(NOW.plusSeconds(10), attempts.get(1).getFinishedAt());
        assertEquals(NOW.plusSeconds(30), attempts.get(2).getFinishedAt());
        assertTrue(
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).isEmpty(),
                "A DEAD run must never be claimed again");
    }

    @Test
    void retryWaitRunIsNotClaimedBeforeBackoffAndIsClaimedAfter() {
        Job job = createJob(3, 15, 5);
        jobRunRepository.saveAndFlush(
                JobRun.pendingManual(UUID.randomUUID(), job.getId(), 3, NOW));
        UUID workerId = registerWorker();
        JobHandler failing = failingHandler(new JobExecutionException("temporary"));

        ClaimedRun first = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        execute(first, failing);

        clock.set(NOW.plusSeconds(14));
        assertTrue(
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).isEmpty(),
                "RETRY_WAIT must not be claimable before next_attempt_at");

        clock.set(NOW.plusSeconds(15));
        ClaimedRun retry = runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        assertEquals(2, retry.attemptNo());
        assertNotEquals(first.attemptId(), retry.attemptId());
        assertNotEquals(first.claimToken(), retry.claimToken());
    }

    @Test
    void nonRetryableFailureGoesDeadAfterOneAttempt() {
        Job job = createJob(3, 10, 5);
        JobRun run =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 3, NOW));
        UUID workerId = registerWorker();
        JobHandler permanent =
                failingHandler(JobExecutionException.nonRetryable("invalid configuration"));

        ClaimedRun claim = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        execute(claim, permanent);

        JobRun result = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.DEAD, result.getState());
        assertEquals(1, result.getAttemptCount());
        assertNull(result.getNextAttemptAt());
        assertTrue(result.getErrorMessage().contains("invalid configuration"));
        assertEquals(1, attemptRepository.countByRunId(run.getId()));
        assertEquals(
                AttemptStatus.FAILED,
                attemptRepository.findById(claim.attemptId()).orElseThrow().getStatus());
    }

    @Test
    void jobThatFailsTwiceThenSucceedsEndsSucceededOnAttemptThree() {
        Job job = createJob(3, 5, 5);
        JobRun run =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 3, NOW));
        UUID workerId = registerWorker();
        AtomicInteger calls = new AtomicInteger();
        JobHandler flaky =
                handler(
                        context -> {
                            if (calls.incrementAndGet() <= 2) {
                                throw new JobExecutionException("temporary failure");
                            }
                            return new JobExecutionResult("ok", "final-output");
                        });

        ClaimedRun first = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        execute(first, flaky);
        clock.set(NOW.plusSeconds(5));
        ClaimedRun second =
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        execute(second, flaky);
        clock.set(NOW.plusSeconds(15));
        ClaimedRun third =
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        execute(third, flaky);

        JobRun result = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, result.getState());
        assertEquals(3, result.getAttemptCount());
        assertEquals("final-output", result.getResultOutput());
        assertEquals(NOW.plusSeconds(15), result.getFinishedAt());
        assertNull(result.getNextAttemptAt());
        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId());
        assertEquals(
                List.of(AttemptStatus.FAILED, AttemptStatus.FAILED, AttemptStatus.SUCCEEDED),
                attempts.stream().map(JobRunAttempt::getStatus).toList());
        assertEquals(3, calls.get());
    }

    @Test
    void twoWorkersNeverExecuteTheSameRetryTwice() throws Exception {
        Job job = createJob(3, 5, 5);
        JobRun run =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 3, NOW));
        UUID firstWorker = registerWorker();
        JobHandler failThenSucceed =
                handler(
                        context -> {
                            if (context.attemptNo() == 1) {
                                throw new JobExecutionException("retry me");
                            }
                            return JobExecutionResult.of("recovered");
                        });
        AtomicInteger executions = new AtomicInteger();
        JobHandler counting =
                handler(
                        context -> {
                            executions.incrementAndGet();
                            return failThenSucceed.execute(context);
                        });

        ClaimedRun initial = runClaimer.claim(firstWorker, 1, LEASE, NOW).getFirst();
        execute(initial, counting);
        clock.set(NOW.plusSeconds(5));

        UUID secondWorker = registerWorker();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<List<ClaimedRun>>> futures = new ArrayList<>();
            for (UUID workerId : List.of(firstWorker, secondWorker)) {
                futures.add(
                        workers.submit(
                                () -> {
                                    ready.countDown();
                                    start.await(10, TimeUnit.SECONDS);
                                    return runClaimer.claim(
                                            workerId, 1, LEASE, clock.instant());
                                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            List<ClaimedRun> claimed = new ArrayList<>();
            for (Future<List<ClaimedRun>> future : futures) {
                claimed.addAll(future.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, claimed.size(), "Exactly one worker must claim the retry");
            execute(claimed.getFirst(), counting);
        } finally {
            workers.shutdownNow();
        }

        assertEquals(2, executions.get());
        assertEquals(2, attemptRepository.countByRunId(run.getId()));
        assertEquals(RunState.SUCCEEDED, jobRunRepository.findById(run.getId()).orElseThrow().getState());
        assertEquals(
                List.of(AttemptStatus.FAILED, AttemptStatus.SUCCEEDED),
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId()).stream()
                        .map(JobRunAttempt::getStatus)
                        .toList());
    }

    @Test
    void hangingHandlerIgnoringInterruptsTimesOutWithoutBlockingAnotherRun() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean(false);
        AtomicInteger interrupts = new AtomicInteger();
        JobHandler hangingIgnoringInterrupt =
                handler(
                        context -> {
                            entered.countDown();
                            while (!releaseCountDown(release)) {
                                try {
                                    Thread.sleep(20);
                                } catch (InterruptedException exception) {
                                    interrupts.incrementAndGet();
                                    sawInterrupt.set(true);
                                }
                            }
                            return JobExecutionResult.of("late result");
                        });

        Job timedOutJob = createJob(2, 5, 1);
        JobRun timedOutRun =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), timedOutJob.getId(), 2, NOW));
        UUID workerId = registerWorker();
        ClaimedRun timedOutClaim = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        RunExecutionService hangingService = service(hangingIgnoringInterrupt);

        ExecutorService executionSlot = Executors.newSingleThreadExecutor();
        try {
            Future<?> hangingExecution =
                    executionSlot.submit(
                            () ->
                                    hangingService.execute(
                                            timedOutClaim, new ActiveClaim(timedOutClaim, NOW)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            Await.until(
                    "hanging run to time out",
                    Duration.ofSeconds(10),
                    () ->
                            jobRunRepository.findById(timedOutRun.getId()).orElseThrow().getState()
                                    == RunState.RETRY_WAIT);
            hangingExecution.get(5, TimeUnit.SECONDS);
            assertTrue(sawInterrupt.get(), "watchdog must interrupt the handler thread");
            assertTrue(interrupts.get() >= 1);
            assertEquals(1, release.getCount(), "the abandoned handler must still be running");

            Job normalJob = createJob(1, 0, 5);
            JobRun normalRun =
                    jobRunRepository.saveAndFlush(
                            JobRun.pendingManual(
                                    UUID.randomUUID(), normalJob.getId(), 1, clock.instant()));
            ClaimedRun normalClaim =
                    runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
            Future<?> normalExecution =
                    executionSlot.submit(
                            () ->
                                    service(handler(context -> JobExecutionResult.of("normal")))
                                            .execute(
                                                    normalClaim,
                                                    new ActiveClaim(normalClaim, clock.instant())));
            normalExecution.get(5, TimeUnit.SECONDS);
            assertEquals(
                    RunState.SUCCEEDED,
                    jobRunRepository.findById(normalRun.getId()).orElseThrow().getState());
            assertEquals(1, release.getCount(), "normal run completed while handler was abandoned");

            JobRun timedOut = jobRunRepository.findById(timedOutRun.getId()).orElseThrow();
            assertEquals(AttemptStatus.TIMED_OUT,
                    attemptRepository.findById(timedOutClaim.attemptId()).orElseThrow().getStatus());
            assertEquals(NOW.plusSeconds(5), timedOut.getNextAttemptAt());

            clock.set(NOW.plusSeconds(5));
            ClaimedRun retry =
                    runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
            execute(retry, handler(context -> new JobExecutionResult("new", "newer-result")));
            assertEquals(
                    RunState.SUCCEEDED,
                    jobRunRepository.findById(timedOutRun.getId()).orElseThrow().getState());

            assertFalse(
                    runCompletion.completeSuccess(
                            timedOutClaim.runId(),
                            timedOutClaim.attemptId(),
                            timedOutClaim.claimToken(),
                            "stale-result",
                            "stale-summary",
                            clock.instant()),
                    "late completion from the timed-out attempt must be rejected by the fence");
            JobRun finalRun = jobRunRepository.findById(timedOutRun.getId()).orElseThrow();
            assertEquals(RunState.SUCCEEDED, finalRun.getState());
            assertEquals("newer-result", finalRun.getResultOutput());
            assertEquals("new", finalRun.getResultSummary());
            assertEquals(
                    List.of(AttemptStatus.TIMED_OUT, AttemptStatus.SUCCEEDED),
                    attemptRepository.findByRunIdOrderByAttemptNoAsc(timedOutRun.getId()).stream()
                            .map(JobRunAttempt::getStatus)
                            .toList());
        } finally {
            release.countDown();
            executionSlot.shutdownNow();
        }
    }

    @Test
    void timeoutsCountTowardMaxAttemptsAndEndDeadWhenExhausted() {
        Job job = createJob(2, 5, 1);
        JobRun run =
                jobRunRepository.saveAndFlush(
                        JobRun.pendingManual(UUID.randomUUID(), job.getId(), 2, NOW));
        UUID workerId = registerWorker();
        JobHandler hanging =
                handler(
                        context -> {
                            Thread.sleep(10_000);
                            return JobExecutionResult.of("never");
                        });
        RunExecutionService service = service(hanging);

        ClaimedRun first = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        service.execute(first, new ActiveClaim(first, NOW));
        JobRun afterFirst = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, afterFirst.getState());
        assertEquals(1, afterFirst.getAttemptCount());

        clock.set(NOW.plusSeconds(5));
        ClaimedRun second =
                runClaimer.claim(workerId, 1, LEASE, clock.instant()).getFirst();
        service.execute(second, new ActiveClaim(second, clock.instant()));

        JobRun afterSecond = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.DEAD, afterSecond.getState());
        assertEquals(2, afterSecond.getAttemptCount());
        assertNull(afterSecond.getNextAttemptAt());
        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId());
        assertEquals(
                List.of(AttemptStatus.TIMED_OUT, AttemptStatus.TIMED_OUT),
                attempts.stream().map(JobRunAttempt::getStatus).toList());
    }

    private void execute(ClaimedRun claim, JobHandler handler) {
        service(handler).execute(claim, new ActiveClaim(claim, clock.instant()));
    }

    private RunExecutionService service(JobHandler handler) {
        return new RunExecutionService(
                new JobHandlerRegistry(List.of(handler)),
                runCompletion,
                runLogRepository,
                secretRedactor,
                new ClaimRegistry(),
                clock,
                3600);
    }

    private static boolean releaseCountDown(CountDownLatch latch) {
        return latch.getCount() == 0;
    }

    private Job createJob(int maxAttempts, int retryBackoffSeconds, int timeoutSeconds) {
        Job job =
                new Job(
                        UUID.randomUUID(),
                        "retry-test-job-" + UUID.randomUUID(),
                        JobType.HTTP,
                        Map.of("url", "http://example.com/"),
                        ScheduleKind.MANUAL,
                        null,
                        null,
                        "UTC",
                        true,
                        maxAttempts,
                        retryBackoffSeconds,
                        timeoutSeconds,
                        null,
                        userId,
                        NOW);
        return jobRepository.saveAndFlush(job);
    }

    private UUID registerWorker() {
        UUID workerId = UUID.randomUUID();
        workerRegistry.register(workerId, "retry-host", 1, "test", clock.instant());
        return workerId;
    }

    private static JobHandler failingHandler(Exception failure) {
        return handler(
                context -> {
                    if (failure instanceof Exception exception) {
                        throw exception;
                    }
                    throw new IllegalStateException("unexpected failure type");
                });
    }

    private static JobHandler handler(HandlerBody body) {
        return new JobHandler() {
            @Override
            public boolean supports(JobType jobType) {
                return jobType == JobType.HTTP;
            }

            @Override
            public JobExecutionResult execute(JobExecutionContext context) throws Exception {
                return body.run(context);
            }
        };
    }

    @FunctionalInterface
    private interface HandlerBody {
        JobExecutionResult run(JobExecutionContext context) throws Exception;
    }
}
