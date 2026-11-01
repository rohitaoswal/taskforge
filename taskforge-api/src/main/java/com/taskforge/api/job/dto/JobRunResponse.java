package com.taskforge.api.job.dto;

import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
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
                run.getCreatedAt(),
                run.getUpdatedAt());
    }
}
