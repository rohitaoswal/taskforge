package com.taskforge.api.job.dto;

import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
import com.taskforge.core.persistence.JobRunSummary;
import java.time.Instant;
import java.util.UUID;

public record JobRunResponse(
        UUID id,
        UUID jobId,
        TriggerKind triggerKind,
        Instant scheduledFor,
        RunState state,
        int attemptCount,
        int maxAttempts,
        Instant nextAttemptAt,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt) {

    public static JobRunResponse from(JobRun run) {
        return new JobRunResponse(
                run.getId(),
                run.getJobId(),
                run.getTriggerKind(),
                run.getScheduledFor(),
                run.getState(),
                run.getAttemptCount(),
                run.getMaxAttempts(),
                run.getNextAttemptAt(),
                run.getStartedAt(),
                run.getFinishedAt(),
                run.getCreatedAt(),
                run.getUpdatedAt());
    }

    public static JobRunResponse from(JobRunSummary run) {
        return new JobRunResponse(
                run.id(),
                run.jobId(),
                run.triggerKind(),
                run.scheduledFor(),
                run.state(),
                run.attemptCount(),
                run.maxAttempts(),
                run.nextAttemptAt(),
                run.startedAt(),
                run.finishedAt(),
                run.createdAt(),
                run.updatedAt());
    }
}
