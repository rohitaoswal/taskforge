package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.ClaimedRun;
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
import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.time.ClockTimeSource;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.WorkerRepository;
import com.taskforge.worker.recovery.LeaseReaper;
import com.taskforge.worker.config.WorkerProperties;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class RunReaperIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    private RunReaper runReaper;

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunCompletion runCompletion;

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
    private LeaseReaper leaseReaper;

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
                                        "reaper-test@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void expiredLeaseIsRequeuedAndSecondWorkerCompletesAttemptTwo() {
        Job job = createJob("reaper-retry", 3, 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID worker1 = registerWorker("host-1", NOW);
        ClaimedRun first = runClaimer.claim(worker1, 1, LEASE, NOW).getFirst();

        Instant reapAt = NOW.plusSeconds(31);
        assertEquals(1, runReaper.recoverExpired(reapAt, 20, 3600));

        JobRunAttempt firstAttempt =
                attemptRepository.findById(first.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.LEASE_EXPIRED, firstAttempt.getStatus());
        assertEquals(reapAt, firstAttempt.getFinishedAt());
        assertEquals("lease expired", firstAttempt.getErrorMessage());

        JobRun afterReap = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, afterReap.getState());
        assertEquals(1, afterReap.getAttemptCount());
        assertNull(afterReap.getClaimedBy());
        assertNull(afterReap.getClaimToken());
        assertNull(afterReap.getLeaseExpiresAt());
        assertEquals(reapAt.plusSeconds(2), afterReap.getNextAttemptAt());
        assertTrue(afterReap.getErrorMessage().contains("lease expired"));

        UUID earlyWorker = registerWorker("host-2-early", reapAt);
        assertTrue(
                runClaimer
                        .claim(earlyWorker, 1, LEASE, reapAt.plusSeconds(1))
                        .isEmpty());

        UUID worker2 = registerWorker("host-2", reapAt);
        ClaimedRun second =
                runClaimer.claim(worker2, 1, LEASE, reapAt.plusSeconds(2)).getFirst();
        assertEquals(2, second.attemptNo());
        assertNotEquals(first.claimToken(), second.claimToken());
        assertNotEquals(worker1, second.workerId());

        assertTrue(
                runCompletion.completeSuccess(
                        second.runId(),
                        second.attemptId(),
                        second.claimToken(),
                        "ok",
                        "completed after recovery",
                        reapAt.plusSeconds(3)));

        JobRun finalRun = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.SUCCEEDED, finalRun.getState());
        assertEquals(2, finalRun.getAttemptCount());
        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(run.getId());
        assertEquals(2, attempts.size());
        assertEquals(AttemptStatus.LEASE_EXPIRED, attempts.get(0).getStatus());
        assertEquals(AttemptStatus.SUCCEEDED, attempts.get(1).getStatus());
        assertEquals(1, attempts.get(0).getAttemptNo());
        assertEquals(2, attempts.get(1).getAttemptNo());
    }

    @Test
    void exhaustedAttemptsMoveRunToDead() {
        Job job = createJob("reaper-dead", 1, 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID worker = registerWorker("dead-host", NOW);
        ClaimedRun first = runClaimer.claim(worker, 1, LEASE, NOW).getFirst();

        Instant reapAt = NOW.plusSeconds(31);
        assertEquals(1, runReaper.recoverExpired(reapAt, 20, 3600));

        JobRun dead = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.DEAD, dead.getState());
        assertEquals(reapAt, dead.getFinishedAt());
        assertNull(dead.getNextAttemptAt());
        assertEquals(
                AttemptStatus.LEASE_EXPIRED,
                attemptRepository.findById(first.attemptId()).orElseThrow().getStatus());

        UUID anotherWorker = registerWorker("dead-host-2", reapAt);
        assertTrue(
                runClaimer.claim(anotherWorker, 10, LEASE, reapAt.plusSeconds(3600)).isEmpty());
    }

    @Test
    void onlyRunsPastTheirLeaseAreRecovered() {
        Job job = createJob("reaper-boundary", 3, 1);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, NOW));
        UUID worker = registerWorker("boundary-host", NOW);
        ClaimedRun claim = runClaimer.claim(worker, 1, LEASE, NOW).getFirst();

        assertEquals(0, runReaper.recoverExpired(NOW.plusSeconds(30), 20, 3600));
        JobRun stillRunning = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RUNNING, stillRunning.getState());
        assertEquals(claim.claimToken(), stillRunning.getClaimToken());
        assertEquals(
                AttemptStatus.RUNNING,
                attemptRepository.findById(claim.attemptId()).orElseThrow().getStatus());

        assertEquals(1, runReaper.recoverExpired(NOW.plusSeconds(31), 20, 3600));
        assertEquals(
                RunState.RETRY_WAIT,
                jobRunRepository.findById(run.getId()).orElseThrow().getState());
    }

    @Test
    void concurrentReapersRecoverEachExpiredRunExactlyOnce() throws Exception {
        int runCount = 50;
        List<JobRun> runs = new ArrayList<>();
        for (int i = 0; i < runCount; i++) {
            Job job = createJob("reaper-concurrent-" + i, 3, 1);
            runs.add(jobRunRepository.saveAndFlush(pendingRun(job, NOW)));
        }
        UUID worker = registerWorker("concurrent-reaper-host", NOW);
        List<ClaimedRun> claims = runClaimer.claim(worker, runCount, LEASE, NOW);
        assertEquals(runCount, claims.size());

        Instant reapAt = NOW.plusSeconds(31);
        int reaperThreads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(reaperThreads);
        CountDownLatch ready = new CountDownLatch(reaperThreads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < reaperThreads; i++) {
                futures.add(
                        executor.submit(
                                () -> {
                                    ready.countDown();
                                    assertTrue(start.await(10, TimeUnit.SECONDS));
                                    return runReaper.recoverExpired(reapAt, 20, 3600);
                                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int totalRecovered = 0;
            for (Future<Integer> future : futures) {
                totalRecovered += future.get(30, TimeUnit.SECONDS);
            }
            assertEquals(runCount, totalRecovered);
        } finally {
            executor.shutdownNow();
        }

        List<JobRunAttempt> attempts = attemptRepository.findAll();
        assertEquals(runCount, attempts.size());
        assertTrue(attempts.stream().allMatch(a -> a.getStatus() == AttemptStatus.LEASE_EXPIRED));
        assertTrue(
                jobRunRepository.findAll().stream()
                        .allMatch(r -> r.getState() == RunState.RETRY_WAIT));
        assertEquals(
                runCount,
                attempts.stream().map(JobRunAttempt::getRunId).distinct().count());
        for (JobRun run : runs) {
            assertNotNull(run.getId());
        }
    }

    @Test
    void leaseReaperMarksStaleWorkersAndRecoversExpiredRuns() {
        Instant oldTime = NOW.minusSeconds(31);
        UUID staleWorker = registerWorker("stale-host", oldTime);
        UUID freshWorker = registerWorker("fresh-host", NOW);
        Job job = createJob("reaper-stale-worker", 3, 2);
        JobRun run = jobRunRepository.saveAndFlush(pendingRun(job, oldTime));
        ClaimedRun claim = runClaimer.claim(staleWorker, 1, LEASE, oldTime).getFirst();
        assertEquals(oldTime.plusSeconds(30), claim.leaseExpiresAt());

        clock.set(NOW);
        LeaseReaper.Outcome outcome = leaseReaper.recoverOnce();

        assertEquals(1, outcome.staleWorkers());
        assertEquals(1, outcome.recoveredRuns());
        assertEquals(NOW, workerRepository.findById(staleWorker).orElseThrow().getStoppedAt());
        assertNull(workerRepository.findById(freshWorker).orElseThrow().getStoppedAt());
        JobRun recovered = jobRunRepository.findById(run.getId()).orElseThrow();
        assertEquals(RunState.RETRY_WAIT, recovered.getState());
        assertEquals(NOW.plusSeconds(2), recovered.getNextAttemptAt());
        assertEquals(
                AttemptStatus.LEASE_EXPIRED,
                attemptRepository.findById(claim.attemptId()).orElseThrow().getStatus());
    }

    @Test
    void leaseReaperUsesConfiguredSharedHeartbeatStaleness() {
        UUID staleWorker = registerWorker("configured-stale", NOW.minusSeconds(6));
        UUID liveWorker = registerWorker("configured-live", NOW.minusSeconds(4));
        WorkerProperties properties =
                new WorkerProperties(
                        true,
                        Duration.ofSeconds(2),
                        1,
                        Duration.ofSeconds(1),
                        10,
                        Duration.ofSeconds(1),
                        20,
                        3600,
                        10,
                        "test",
                        Duration.ofSeconds(5));
        LeaseReaper configuredReaper =
                new LeaseReaper(
                        runReaper, workerRegistry, properties, new ClockTimeSource(clock));

        LeaseReaper.Outcome outcome = configuredReaper.recoverOnce();

        assertEquals(1, outcome.staleWorkers());
        assertEquals(NOW, workerRepository.findById(staleWorker).orElseThrow().getStoppedAt());
        assertNull(workerRepository.findById(liveWorker).orElseThrow().getStoppedAt());
    }

    private UUID registerWorker(String hostname, Instant at) {
        UUID workerId = UUID.randomUUID();
        workerRegistry.register(workerId, hostname, 1, "test", at);
        return workerId;
    }

    private Job createJob(String name, int maxAttempts, int retryBackoffSeconds) {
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
                        retryBackoffSeconds,
                        30,
                        null,
                        userId,
                        NOW);
        return jobRepository.saveAndFlush(job);
    }

    private static JobRun pendingRun(Job job, Instant createdAt) {
        return JobRun.pendingManual(
                UUID.randomUUID(), job.getId(), job.getMaxAttempts(), createdAt);
    }
}
