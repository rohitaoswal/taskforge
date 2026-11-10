package com.taskforge.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.Role;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.model.TriggerKind;
import com.taskforge.core.repository.AppUserRepository;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.scheduling.MaterializationOutcome;
import com.taskforge.core.scheduling.RunMaterializer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({RunMaterializerIntegrationTest.MutableClockConfig.class, TestHostResolverConfig.class})
class RunMaterializerIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @Autowired
    private RunMaterializer runMaterializer;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobRunRepository jobRunRepository;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MutableClock clock;

    private UUID userId;

    @BeforeEach
    void setUp() {
        jobRunRepository.deleteAll();
        jobRepository.deleteAll();
        userRepository.deleteAll();
        clock.set(NOW);
        userId =
                userRepository
                        .saveAndFlush(
                                new AppUser(
                                        UUID.randomUUID(),
                                        "scheduler@example.com",
                                        "hash",
                                        Role.USER,
                                        NOW))
                        .getId();
    }

    @Test
    void materializesDueCronJobOnceAndAdvancesNextRunStrictlyIntoTheFuture() {
        Job job =
                createJob(
                        "due-cron",
                        ScheduleKind.CRON,
                        "0 0 * * * *",
                        null,
                        "UTC",
                        NOW,
                        true);

        MaterializationOutcome outcome = runMaterializer.materializeDueJobs(100);

        assertEquals(new MaterializationOutcome(1, 1), outcome);
        List<JobRun> runs = runsFor(job.getId());
        assertEquals(1, runs.size());
        JobRun run = runs.getFirst();
        assertEquals(TriggerKind.SCHEDULED, run.getTriggerKind());
        assertEquals(NOW, run.getScheduledFor());
        assertEquals(RunState.PENDING, run.getState());
        assertEquals(0, run.getAttemptCount());
        assertEquals(3, run.getMaxAttempts());
        assertEquals(NOW, run.getNextAttemptAt());

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertEquals(Instant.parse("2026-12-21T11:00:00Z"), reloaded.getNextRunAt());
        assertTrue(reloaded.getNextRunAt().isAfter(NOW));

        assertEquals(
                new MaterializationOutcome(0, 0),
                runMaterializer.materializeDueJobs(100));
        assertEquals(1, runsFor(job.getId()).size());
    }

    @Test
    void materializesDueOnceJobExactlyOnceAndClearsNextRun() {
        Instant due = NOW.minus(Duration.ofHours(1));
        Job job =
                createJob(
                        "due-once", ScheduleKind.ONCE, null, due, "UTC", due, true);

        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(100));
        List<JobRun> runs = runsFor(job.getId());
        assertEquals(1, runs.size());
        assertEquals(due, runs.getFirst().getScheduledFor());
        assertEquals(NOW, runs.getFirst().getNextAttemptAt());
        assertNull(jobRepository.findById(job.getId()).orElseThrow().getNextRunAt());

        assertEquals(
                new MaterializationOutcome(0, 0),
                runMaterializer.materializeDueJobs(100));
        assertEquals(1, runsFor(job.getId()).size());
    }

    @Test
    void longDowntimeProducesExactlyOneRunNotZeroOrABacklog() {
        Job job =
                createJob(
                        "long-downtime-cron",
                        ScheduleKind.CRON,
                        "* * * * * *",
                        null,
                        "UTC",
                        NOW.minus(Duration.ofMinutes(5)),
                        true);

        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(100));
        List<JobRun> runs = runsFor(job.getId());
        assertEquals(1, runs.size());
        assertEquals(NOW.minus(Duration.ofMinutes(5)), runs.getFirst().getScheduledFor());
        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertEquals(NOW.plusSeconds(1), reloaded.getNextRunAt());

        assertEquals(
                new MaterializationOutcome(0, 0),
                runMaterializer.materializeDueJobs(100));
        assertEquals(1, runsFor(job.getId()).size());

        clock.set(NOW.plus(Duration.ofMinutes(10)));
        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(100));
        assertEquals(2, runsFor(job.getId()).size());
    }

    @Test
    void shortDowntimeProducesOneRunNotOnePerMissedOccurrence() {
        Job job =
                createJob(
                        "short-downtime",
                        ScheduleKind.CRON,
                        "* * * * * *",
                        null,
                        "UTC",
                        NOW.minusSeconds(5),
                        true);

        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(100));
        List<JobRun> runs = runsFor(job.getId());
        assertEquals(1, runs.size());
        assertEquals(NOW.minusSeconds(5), runs.getFirst().getScheduledFor());
        assertEquals(
                NOW.plusSeconds(1),
                jobRepository.findById(job.getId()).orElseThrow().getNextRunAt());
    }

    @Test
    void skipsDisabledDeletedAndManualJobs() {
        Job disabled =
                createJob(
                        "disabled-job",
                        ScheduleKind.CRON,
                        "0 0 * * * *",
                        null,
                        "UTC",
                        NOW,
                        true);
        jdbc.update("UPDATE job SET enabled = FALSE WHERE id = ?", disabled.getId());

        Job deleted =
                createJob(
                        "deleted-job",
                        ScheduleKind.CRON,
                        "0 0 * * * *",
                        null,
                        "UTC",
                        NOW,
                        true);
        jdbc.update(
                "UPDATE job SET enabled = FALSE, deleted_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                deleted.getId());

        createJob("manual-job", ScheduleKind.MANUAL, null, null, "UTC", null, true);
        Job enabled =
                createJob(
                        "enabled-job",
                        ScheduleKind.CRON,
                        "0 0 * * * *",
                        null,
                        "UTC",
                        NOW,
                        true);

        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(100));
        assertTrue(runsFor(disabled.getId()).isEmpty());
        assertTrue(runsFor(deleted.getId()).isEmpty());
        assertEquals(1, runsFor(enabled.getId()).size());
        assertEquals(1, jobRunRepository.count());
    }

    @Test
    void twoConcurrentSchedulersCreateExactlyOneRunPerDueJob() throws Exception {
        int jobCount = 30;
        List<UUID> jobIds = new ArrayList<>();
        for (int i = 0; i < jobCount; i++) {
            jobIds.add(
                    createJob(
                                    "concurrent-" + i,
                                    ScheduleKind.CRON,
                                    "0 0 * * * *",
                                    null,
                                    "UTC",
                                    NOW,
                                    true)
                            .getId());
        }

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<MaterializationOutcome> tick =
                () -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return runMaterializer.materializeDueJobs(100);
                };
        try {
            Future<MaterializationOutcome> first = executor.submit(tick);
            Future<MaterializationOutcome> second = executor.submit(tick);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            MaterializationOutcome firstOutcome = first.get(30, TimeUnit.SECONDS);
            MaterializationOutcome secondOutcome = second.get(30, TimeUnit.SECONDS);

            assertEquals(
                    jobCount, firstOutcome.dueJobs() + secondOutcome.dueJobs());
            assertEquals(
                    jobCount,
                    firstOutcome.runsCreated() + secondOutcome.runsCreated());
        } finally {
            executor.shutdownNow();
        }

        List<JobRun> runs = jobRunRepository.findAll();
        assertEquals(jobCount, runs.size());
        assertEquals(
                jobCount, runs.stream().map(JobRun::getJobId).distinct().count());
        for (UUID jobId : jobIds) {
            Job job = jobRepository.findById(jobId).orElseThrow();
            assertNotNull(job.getNextRunAt());
            assertTrue(job.getNextRunAt().isAfter(NOW));
        }
    }

    @Test
    void batchSizeBoundsTheDueJobsProcessedPerTick() {
        for (int i = 0; i < 3; i++) {
            createJob(
                    "batch-" + i,
                    ScheduleKind.CRON,
                    "0 0 * * * *",
                    null,
                    "UTC",
                    NOW,
                    true);
        }

        assertEquals(
                new MaterializationOutcome(2, 2),
                runMaterializer.materializeDueJobs(2));
        assertEquals(
                new MaterializationOutcome(1, 1),
                runMaterializer.materializeDueJobs(2));
        assertEquals(
                new MaterializationOutcome(0, 0),
                runMaterializer.materializeDueJobs(2));
    }

    private Job createJob(
            String name,
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            Instant nextRunAt,
            boolean enabled) {
        return jobRepository.saveAndFlush(
                new Job(
                        UUID.randomUUID(),
                        name,
                        JobType.REPORT,
                        Map.of("reportName", "summary"),
                        scheduleKind,
                        cronExpression,
                        oneTimeAt,
                        timeZone,
                        enabled,
                        3,
                        60,
                        60,
                        nextRunAt,
                        userId,
                        NOW));
    }

    private List<JobRun> runsFor(UUID jobId) {
        return jobRunRepository.findAll().stream()
                .filter(run -> run.getJobId().equals(jobId))
                .toList();
    }

    static final class MutableClock extends Clock {

        private volatile Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void set(Instant instant) {
            this.current = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @TestConfiguration
    static class MutableClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(NOW);
        }
    }
}
