package com.taskforge.core.execution;

import com.taskforge.core.model.Job;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record ClaimedRun(
        UUID runId,
        UUID jobId,
        long attemptId,
        int attemptNo,
        int maxAttempts,
        UUID workerId,
        UUID claimToken,
        Instant leaseExpiresAt,
        Job job) {

    public ClaimedRun {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(claimToken, "claimToken must not be null");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt must not be null");
        Objects.requireNonNull(job, "job must not be null");
        if (attemptNo < 1) {
            throw new IllegalArgumentException("attemptNo must be at least 1");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
    }
}
