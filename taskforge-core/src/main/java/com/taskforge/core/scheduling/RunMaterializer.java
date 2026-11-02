package com.taskforge.core.scheduling;

import com.taskforge.core.model.Job;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

public class RunMaterializer {

    private final JobRepository jobRepository;
    private final JobRunRepository jobRunRepository;
    private final CronNextRunCalculator nextRunCalculator;
    private final Clock clock;
    private final Duration misfireGrace;

    public RunMaterializer(
            JobRepository jobRepository,
            JobRunRepository jobRunRepository,
            CronNextRunCalculator nextRunCalculator,
            Clock clock,
            Duration misfireGrace) {
        this.jobRepository = Objects.requireNonNull(jobRepository, "jobRepository must not be null");
        this.jobRunRepository =
                Objects.requireNonNull(jobRunRepository, "jobRunRepository must not be null");
        this.nextRunCalculator =
                Objects.requireNonNull(
                        nextRunCalculator, "nextRunCalculator must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.misfireGrace = Objects.requireNonNull(misfireGrace, "misfireGrace must not be null");
        if (misfireGrace.isNegative()) {
            throw new IllegalArgumentException("misfireGrace must not be negative");
        }
    }

    @Transactional
    public MaterializationOutcome materializeDueJobs(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1");
        }
        Instant referenceInstant = clock.instant();
        List<Job> dueJobs =
                jobRepository.findDueJobsForMaterialization(referenceInstant, batchSize);
        int runsCreated = 0;
        for (Job job : dueJobs) {
            switch (job.getScheduleKind()) {
                case MANUAL -> {
                    // MANUAL jobs have no next_run_at, so the due query never returns them.
                }
                case ONCE -> {
                    runsCreated +=
                            jobRunRepository.insertScheduledRunIfAbsent(
                                    UUID.randomUUID(),
                                    job.getId(),
                                    job.getNextRunAt(),
                                    job.getMaxAttempts(),
                                    referenceInstant,
                                    referenceInstant);
                    job.reschedule(null, referenceInstant);
                }
                case CRON -> {
                    Instant scheduledFor = job.getNextRunAt();
                    if (!scheduledFor.isBefore(referenceInstant.minus(misfireGrace))) {
                        runsCreated +=
                                jobRunRepository.insertScheduledRunIfAbsent(
                                        UUID.randomUUID(),
                                        job.getId(),
                                        scheduledFor,
                                        job.getMaxAttempts(),
                                        referenceInstant,
                                        referenceInstant);
                    }
                    Instant nextRunAt =
                            nextRunCalculator
                                    .nextAfter(
                                            ScheduleKind.CRON,
                                            job.getCronExpression(),
                                            null,
                                            job.getTimeZone(),
                                            referenceInstant)
                                    .orElse(null);
                    job.reschedule(nextRunAt, referenceInstant);
                }
            }
        }
        jobRepository.flush();
        return new MaterializationOutcome(dueJobs.size(), runsCreated);
    }
}
