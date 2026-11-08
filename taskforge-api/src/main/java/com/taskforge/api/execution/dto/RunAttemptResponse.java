package com.taskforge.api.execution.dto;

import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.UUID;

public record RunAttemptResponse(
        long id,
        int attemptNo,
        UUID workerId,
        AttemptStatus status,
        Instant startedAt,
        Instant heartbeatAt,
        Instant leaseExpiresAt,
        Instant finishedAt,
        String errorMessage) {

    public static RunAttemptResponse from(JobRunAttempt attempt, SecretRedactor redactor) {
        return new RunAttemptResponse(
                attempt.getId(),
                attempt.getAttemptNo(),
                attempt.getWorkerId(),
                attempt.getStatus(),
                attempt.getStartedAt(),
                attempt.getHeartbeatAt(),
                attempt.getLeaseExpiresAt(),
                attempt.getFinishedAt(),
                redactor.redactText(attempt.getErrorMessage()));
    }
}
