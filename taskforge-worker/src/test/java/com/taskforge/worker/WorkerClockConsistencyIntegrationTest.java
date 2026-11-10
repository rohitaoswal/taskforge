package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.WorkerRepository;
import com.taskforge.core.time.TimeSource;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.ActiveClaim;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.PostgresTestSupport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(WorkerClockConsistencyIntegrationTest.SkewedClockConfig.class)
class WorkerClockConsistencyIntegrationTest extends PostgresTestSupport {

    @Autowired
    private TimeSource timeSource;

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunLeaseRenewer leaseRenewer;

    @Autowired
    private WorkerRegistry workerRegistry;

    @Autowired
    private ClaimRegistry claimRegistry;

    @Autowired
    private LeaseReaper leaseReaper;

    @Autowired
    private HeartbeatService heartbeatService;

    @Autowired
    private WorkerIdentity identity;

    @Autowired
    private WorkerRuntime runtime;

    @Autowired
    private WorkerRepository workerRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobRunRepository runRepository;

    @Autowired
    private JobRunAttemptRepository attemptRepository;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MutableClock workerClock;

    @BeforeEach
    void cleanDatabase() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void skewedWorkerClockCannotStealDelayReapOrStaleAHealthyRun() {
        Instant databaseNow = timeSource.now();
        UUID userId =
                userRepository
                        .saveAndFlush(
                                new AppUser(
                                        UUID.randomUUID(),
                                        "clock-test@example.com",
                                        "hash",
                                        Role.USER,
                                        databaseNow))
                        .getId();
        Job job =
                jobRepository.saveAndFlush(
                        new Job(
                                UUID.randomUUID(),
                                "clock-consistency",
                                JobType.HTTP,
                                Map.of("url", "http://example.com/"),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                true,
                                3,
                                1,
                                10,
                                null,
                                userId,
                                databaseNow));
        JobRun dueRun =
                runRepository.saveAndFlush(
                        JobRun.pendingManual(
                                UUID.randomUUID(), job.getId(), 3, databaseNow.minusSeconds(1)));
        workerRegistry.register(identity.workerId(), "clock-test", 1, "test", databaseNow);
        ClaimedRun claim =
                runClaimer
                        .claim(identity.workerId(), 1, Duration.ofSeconds(30), timeSource.now())
                        .getFirst();

        workerClock.set(timeSource.now().plus(Duration.ofMinutes(10)));
        ActiveClaim active = new ActiveClaim(claim, timeSource.now());
        claimRegistry.register(active);

        var reapWhileLocalClockAhead = leaseReaper.recoverOnce();
        assertEquals(0, reapWhileLocalClockAhead.recoveredRuns());
        assertEquals(0, reapWhileLocalClockAhead.staleWorkers());
        assertEquals(
                RunState.RUNNING, runRepository.findById(claim.runId()).orElseThrow().getState());
        assertNull(workerRepository.findById(identity.workerId()).orElseThrow().getStoppedAt());

        Instant beforeHeartbeat = timeSource.now();
        workerClock.set(beforeHeartbeat.minus(Duration.ofMinutes(10)));
        heartbeatService.heartbeatOnce();
        JobRunAttempt attempt =
                attemptRepository.findById(claim.attemptId()).orElseThrow();
        assertTrue(attempt.getLeaseExpiresAt().isAfter(beforeHeartbeat.plusSeconds(29)));
        assertEquals(0, leaseReaper.recoverOnce().recoveredRuns());

        JobRun futureRun =
                runRepository.saveAndFlush(
                        JobRun.pendingManual(
                                UUID.randomUUID(),
                                job.getId(),
                                3,
                                timeSource.now().plus(Duration.ofMinutes(5))));
        workerClock.set(timeSource.now().plus(Duration.ofMinutes(20)));
        runtime.start();
        try {
            runtime.pollOnce();
        } finally {
            runtime.shutdown();
        }
        assertEquals(
                RunState.PENDING,
                runRepository.findById(futureRun.getId()).orElseThrow().getState());
        assertEquals(
                RunState.RUNNING, runRepository.findById(dueRun.getId()).orElseThrow().getState());
    }

    @TestConfiguration
    static class SkewedClockConfig {

        @Bean
        @Primary
        MutableClock skewedWorkerClock() {
            return new MutableClock(Instant.parse("2026-12-23T00:00:00Z"));
        }
    }
}
