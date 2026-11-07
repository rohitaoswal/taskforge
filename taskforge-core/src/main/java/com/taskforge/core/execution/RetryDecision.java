package com.taskforge.core.execution;

import com.taskforge.core.model.RunState;
import java.time.Instant;
import java.util.Objects;

public record RetryDecision(RunState nextState, Instant nextAttemptAt) {

    public RetryDecision {
        Objects.requireNonNull(nextState, "nextState must not be null");
        if (nextState != RunState.RETRY_WAIT && nextState != RunState.DEAD) {
            throw new IllegalArgumentException("nextState must be RETRY_WAIT or DEAD");
        }
        if ((nextState == RunState.RETRY_WAIT) != (nextAttemptAt != null)) {
            throw new IllegalArgumentException(
                    "nextAttemptAt must be set exactly when nextState is RETRY_WAIT");
        }
    }
}
