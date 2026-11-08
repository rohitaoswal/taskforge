package com.taskforge.api.execution.dto;

import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RunDetailResponse(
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
        Instant updatedAt,
        String resultSummary,
        String resultOutput,
        String errorMessage,
        List<RunAttemptResponse> attempts) {

    public static RunDetailResponse from(
            JobRun run, List<JobRunAttempt> attempts, SecretRedactor redactor) {
        return new RunDetailResponse(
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
                run.getUpdatedAt(),
                redactor.redactText(run.getResultSummary()),
                redactor.redactText(run.getResultOutput()),
                redactor.redactText(run.getErrorMessage()),
                attempts.stream()
                        .map(attempt -> RunAttemptResponse.from(attempt, redactor))
                        .toList());
    }
}
