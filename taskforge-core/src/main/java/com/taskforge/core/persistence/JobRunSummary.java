package com.taskforge.core.persistence;

import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
import java.time.Instant;
import java.util.UUID;

public record JobRunSummary(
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
}
