package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.execution.RetryDecision;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class WorkerClaimAndFencingIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunLeaseRenewer leaseRenewer;

    @Autowired
    private WorkerRegistry workerRegistry;

    @Autowired
    private RunCompletion runCompletion;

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
    private JdbcTemplate jdbc;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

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
                                        "worker-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void eightWorkerThreadsClaimTwoHundredRunsExactlyOnce() throws Exception {
        Job job = createJob("claim-concurrency", 3);
        List<JobRun> runs = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            runs.add(pendingRun(job, NOW));
        }
        jobRunRepository.saveAllAndFlush(runs);

        int workerCount = 8;
        List<UUID> workerIds = new ArrayList<>();
        for (int i = 0; i < workerCount; i++) {
            workerIds.add(registerWorker());
        }
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<ClaimedRun> allClaimed = new ConcurrentLinkedQueue<>();
        AtomicInteger claimedCount = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean(false);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (UUID workerId : workerIds) {
                Callable<Void> task =
                        () -> {
                            ready.countDown();
                            assertTrue(start.await(10, TimeUnit.SECONDS));
                            while (!done.get()) {
                                List<ClaimedRun> batch = runClaimer.claim(workerId, 25, LEASE, NOW);
                                for (ClaimedRun claim : batch) {
                                    allClaimed.add(claim);
                                }
                                if (claimedCount.addAndGet(batch.size()) >= 200) {
                                    done.set(true);
                                } else if (batch.isEmpty()) {
                                    Thread.yield();
                                }
                            }
                            return null;
                        };
                futures.add(executor.submit(task));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            assertEquals(200, allClaimed.size());
            assertEquals(
                    200, allClaimed.stream().map(ClaimedRun::runId).distinct().count());
        } finally {
            executor.shutdownNow();
        }

        List<JobRun> reloadedRuns = jobRunRepository.findAll();
        assertEquals(200, reloadedRuns.size());
        for (JobRun run : reloadedRuns) {
            assertEquals(RunState.RUNNING, run.getState());
            assertEquals(1, run.getAttemptCount());
            assertNotNull(run.getClaimedBy());
            assertNotNull(run.getClaimToken());
            assertEquals(NOW.plus(LEASE), run.getLeaseExpiresAt());
            assertNull(run.getNextAttemptAt());
            assertEquals(NOW, run.getStartedAt());
        }

        List<JobRunAttempt> attempts = attemptRepository.findAll();
        assertEquals(200, attempts.size());
        for (JobRunAttempt attempt : attempts) {
            assertEquals(AttemptStatus.RUNNING, attempt.getStatus());
            assertEquals(1, attempt.getAttemptNo());
            assertEquals(NOW, attempt.getStartedAt());
            assertEquals(NOW, attempt.getHeartbeatAt());
            assertEquals(NOW.plus(LEASE), attempt.getLeaseExpiresAt());
            JobRun run = jobRunRepository.findById(attempt.getRunId()).orElseThrow();
            assertEquals(run.getClaimToken(), attempt.getClaimToken());
            assertEquals(run.getClaimedBy(), attempt.getWorkerId());
        }
        assertEquals(200, attempts.stream().map(JobRunAttempt::getRunId).distinct().count());
        assertTrue(runClaimer.claim(registerWorker(), 25, LEASE, NOW).isEmpty());
    }

    @Test
    void claimedRunRenewsLeaseAndFinishesSucceeded() {
        Job job = createJob("renew-success", 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID workerId = registerWorker();
        ClaimedRun claim = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();

        Instant renewalTime = NOW.plusSeconds(10);
        assertTrue(
                leaseRenewer.renew(
                        claim.runId(),
                        claim.attemptId(),
                        workerId,
                        claim.claimToken(),
                        LEASE,
                        renewalTime));

        JobRun renewedRun = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(renewalTime.plus(LEASE), renewedRun.getLeaseExpiresAt());
        JobRunAttempt renewedAttempt =
                attemptRepository.findById(claim.attemptId()).orElseThrow();
        assertEquals(renewalTime, renewedAttempt.getHeartbeatAt());
        assertEquals(renewalTime.plus(LEASE), renewedAttempt.getLeaseExpiresAt());

        Instant completedAt = NOW.plusSeconds(15);
        assertTrue(
                runCompletion.completeSuccess(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        "result-body",
                        "HTTP 200",
                        completedAt));

        JobRun completedRun = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, completedRun.getState());
        assertEquals("result-body", completedRun.getResultOutput());
        assertEquals("HTTP 200", completedRun.getResultSummary());
        assertNull(completedRun.getErrorMessage());
        assertEquals(completedAt, completedRun.getFinishedAt());
        assertNull(completedRun.getClaimedBy());
        assertNull(completedRun.getClaimToken());
        assertNull(completedRun.getLeaseExpiresAt());
        assertNull(completedRun.getNextAttemptAt());
        assertEquals(1, completedRun.getAttemptCount());

        JobRunAttempt completedAttempt =
                attemptRepository.findById(claim.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.SUCCEEDED, completedAttempt.getStatus());
        assertEquals(completedAt, completedAttempt.getFinishedAt());
        assertNull(completedAttempt.getErrorMessage());

        assertFalse(
                runCompletion.completeFailure(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        AttemptStatus.FAILED,
                        new RetryDecision(RunState.DEAD, null),
                        "late failure",
                        completedAt.plusSeconds(1)));
        assertEquals(
                RunState.SUCCEEDED, jobRunRepository.findById(run.getId()).orElseThrow().getState());
    }

    @Test
    void claimSkipsRowsLockedByAnotherTransactionWithoutBlocking() throws Exception {
        Job blockedJob = createJob("locked-job", 2);
        JobRun blockedRun = pendingRun(blockedJob, NOW.minusSeconds(1));
        jobRunRepository.saveAndFlush(blockedRun);

        Job freeJob = createJob("free-job", 2);
        JobRun freeRun = pendingRun(freeJob, NOW);
        jobRunRepository.saveAndFlush(freeRun);

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService locker = Executors.newSingleThreadExecutor();
        Future<?> lockFuture =
                locker.submit(
                        () -> {
                            try (Connection connection = dataSource.getConnection()) {
                                connection.setAutoCommit(false);
                                var statement =
                                        connection.prepareStatement(
                                                "SELECT id FROM job_run WHERE id = ? FOR UPDATE");
                                statement.setObject(1, blockedRun.getId());
                                statement.executeQuery().close();
                                statement.close();
                                locked.countDown();
                                release.await(30, TimeUnit.SECONDS);
                                connection.rollback();
                            } catch (Exception exception) {
                                throw new RuntimeException(exception);
                            }
                        });
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS));

            UUID claimerWorker = registerWorker();
            ExecutorService claimer = Executors.newSingleThreadExecutor();
            try {
                Future<List<ClaimedRun>> claimFuture =
                        claimer.submit(() -> runClaimer.claim(claimerWorker, 10, LEASE, NOW));
                List<ClaimedRun> claimed = claimFuture.get(5, TimeUnit.SECONDS);
                assertEquals(1, claimed.size());
                assertEquals(freeRun.getId(), claimed.getFirst().runId());
            } finally {
                claimer.shutdownNow();
            }
        } finally {
            release.countDown();
            lockFuture.get(10, TimeUnit.SECONDS);
            locker.shutdownNow();
        }
    }

    @Test
    void staleCompletionWithOldTokenChangesNothingAndKeepsNewerAttemptResult() {
        Job job = createJob("stale-completion", 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID worker1 = registerWorker();
        ClaimedRun first = runClaimer.claim(worker1, 1, LEASE, NOW).getFirst();

        simulateLeaseExpiry(first, NOW.plusSeconds(1));

        Instant secondClaimTime = NOW.plusSeconds(5);
        UUID worker2 = registerWorker();
        ClaimedRun second =
                runClaimer.claim(worker2, 1, LEASE, secondClaimTime).getFirst();
        assertEquals(2, second.attemptNo());

        Instant secondCompletion = NOW.plusSeconds(10);
        assertTrue(
                runCompletion.completeSuccess(
                        second.runId(),
                        second.attemptId(),
                        second.claimToken(),
                        "new-output",
                        "new-summary",
                        secondCompletion));

        Instant staleCompletionTime = NOW.plusSeconds(20);
        assertFalse(
                runCompletion.completeFailure(
                        first.runId(),
                        first.attemptId(),
                        first.claimToken(),
                        AttemptStatus.FAILED,
                        new RetryDecision(RunState.DEAD, null),
                        "stale failure",
                        staleCompletionTime));
        assertFalse(
                runCompletion.completeSuccess(
                        first.runId(),
                        first.attemptId(),
                        first.claimToken(),
                        "stale-output",
                        "stale-summary",
                        staleCompletionTime));
        assertFalse(
                leaseRenewer.renew(
                        first.runId(),
                        first.attemptId(),
                        worker1,
                        first.claimToken(),
                        LEASE,
                        staleCompletionTime));

        JobRun finalRun = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, finalRun.getState());
        assertEquals("new-output", finalRun.getResultOutput());
        assertEquals("new-summary", finalRun.getResultSummary());
        assertEquals(secondCompletion, finalRun.getFinishedAt());
        assertNull(finalRun.getErrorMessage());
        assertEquals(2, finalRun.getAttemptCount());

        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId());
        assertEquals(2, attempts.size());
        assertEquals(AttemptStatus.LEASE_EXPIRED, attempts.get(0).getStatus());
        assertEquals(first.claimToken(), attempts.get(0).getClaimToken());
        assertEquals(AttemptStatus.SUCCEEDED, attempts.get(1).getStatus());
        assertEquals(second.claimToken(), attempts.get(1).getClaimToken());
        assertNull(attempts.get(1).getErrorMessage());
    }

    @Test
    void staleLeaseRenewalReturnsFalseWithoutChangingLeases() {
        Job job = createJob("stale-renewal", 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID workerId = registerWorker();
        ClaimedRun claim = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();
        Instant originalLease = NOW.plus(LEASE);

        assertFalse(
                leaseRenewer.renew(
                        claim.runId(),
                        claim.attemptId(),
                        workerId,
                        UUID.randomUUID(),
                        LEASE,
                        NOW.plusSeconds(5)));
        assertFalse(
                leaseRenewer.renew(
                        claim.runId(),
                        claim.attemptId(),
                        UUID.randomUUID(),
                        claim.claimToken(),
                        LEASE,
                        NOW.plusSeconds(5)));
        assertFalse(
                leaseRenewer.renew(
                        claim.runId(),
                        claim.attemptId() + 999,
                        workerId,
                        claim.claimToken(),
                        LEASE,
                        NOW.plusSeconds(5)));

        assertEquals(
                originalLease,
                jobRunRepository.findById(run.getId()).orElseThrow().getLeaseExpiresAt());
        assertEquals(
                originalLease,
                attemptRepository.findById(claim.attemptId()).orElseThrow().getLeaseExpiresAt());
    }

    @Test
    void claimSkipsSoftDeletedJobsFutureRunsAndAlreadyClaimedRuns() {
        Job deletedJob = createJob("deleted-job", 2);
        JobRun deletedRun = jobRunRepository.saveAndFlush(pendingRun(deletedJob, NOW));
        jdbc.update(
                "UPDATE job SET enabled = FALSE, deleted_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                deletedJob.getId());

        Job futureJob = createJob("future-job", 2);
        JobRun futureRun = jobRunRepository.saveAndFlush(pendingRun(futureJob, NOW));
        jdbc.update(
                "UPDATE job_run SET next_attempt_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(NOW.plusSeconds(60), ZoneOffset.UTC),
                futureRun.getId());

        Job normalJob = createJob("normal-job", 2);
        JobRun normalRun = jobRunRepository.saveAndFlush(pendingRun(normalJob, NOW));

        UUID workerId = registerWorker();
        List<ClaimedRun> firstClaim = runClaimer.claim(workerId, 10, LEASE, NOW);
        assertEquals(1, firstClaim.size());
        assertEquals(normalRun.getId(), firstClaim.getFirst().runId());

        assertTrue(runClaimer.claim(workerId, 10, LEASE, NOW).isEmpty());

        List<ClaimedRun> laterClaim =
                runClaimer.claim(registerWorker(), 10, LEASE, NOW.plusSeconds(60));
        assertEquals(1, laterClaim.size());
        assertEquals(futureRun.getId(), laterClaim.getFirst().runId());
        assertEquals(
                RunState.PENDING,
                jobRunRepository.findById(deletedRun.getId()).orElseThrow().getState());
    }

    @Test
    void fencedLogInsertDiscardsStaleTokenAndAcceptsCurrentToken() {
        Job job = createJob("fenced-log", 2);
        jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID workerId = registerWorker();
        ClaimedRun claim = runClaimer.claim(workerId, 1, LEASE, NOW).getFirst();

        assertEquals(
                0,
                runLogRepository.insertFenced(
                        claim.runId(),
                        claim.attemptId(),
                        UUID.randomUUID(),
                        NOW,
                        "INFO",
                        "stale line"));
        assertTrue(runLogRepository.findByRunIdOrderByIdAsc(claim.runId()).isEmpty());

        assertEquals(
                1,
                runLogRepository.insertFenced(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        NOW,
                        "INFO",
                        "current line"));
        List<RunLog> logs = runLogRepository.findByRunIdOrderByIdAsc(claim.runId());
        assertEquals(1, logs.size());
        assertEquals(claim.attemptId(), logs.getFirst().getAttemptId());
        assertEquals("INFO", logs.getFirst().getLevel().name());
        assertEquals("current line", logs.getFirst().getMessage());
        assertEquals(NOW, logs.getFirst().getTs());

        assertTrue(
                runCompletion.completeSuccess(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        null,
                        "done",
                        NOW.plusSeconds(1)));
        assertEquals(
                0,
                runLogRepository.insertFenced(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        NOW.plusSeconds(1),
                        "INFO",
                        "after completion"));
        assertEquals(1, runLogRepository.findByRunIdOrderByIdAsc(claim.runId()).size());
    }

    private void simulateLeaseExpiry(ClaimedRun claim, Instant at) {
        jdbc.update(
                "UPDATE job_run_attempt SET status = 'LEASE_EXPIRED', finished_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC),
                claim.attemptId());
        jdbc.update(
                """
                UPDATE job_run
                SET state = 'RETRY_WAIT',
                    next_attempt_at = ?,
                    claimed_by = NULL,
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    updated_at = ?
                WHERE id = ? AND claim_token = ?
                """,
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC),
                claim.runId(),
                claim.claimToken());
    }

    private UUID registerWorker() {
        UUID workerId = UUID.randomUUID();
        workerRegistry.register(workerId, "test-host", 1, "test", NOW);
        return workerId;
    }

    private Job createJob(String name, int maxAttempts) {
        Job job =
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
                        30,
                        null,
                        userId,
                        NOW);
        return jobRepository.saveAndFlush(job);
    }

    private static JobRun pendingRun(Job job, Instant now) {
        return JobRun.pendingManual(UUID.randomUUID(), job.getId(), job.getMaxAttempts(), now);
    }
}
