package com.taskforge.core.execution;

import com.taskforge.core.model.RunState;
import java.time.Instant;
import java.util.Objects;

public final class RetryPolicy {

    private RetryPolicy() {
    }

    public static RetryDecision decide(
            boolean retryable,
            int attemptCount,
            int maxAttempts,
            int retryBackoffSeconds,
            int maxBackoffSeconds,
            Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (attemptCount < 1) {
            throw new IllegalArgumentException("attemptCount must be at least 1");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (retryBackoffSeconds < 0 || maxBackoffSeconds < 0) {
            throw new IllegalArgumentException("backoff values must not be negative");
        }
        if (!retryable || attemptCount >= maxAttempts) {
            return new RetryDecision(RunState.DEAD, null);
        }
        return new RetryDecision(
                RunState.RETRY_WAIT,
                now.plus(
                        RetryBackoff.delay(
                                retryBackoffSeconds, attemptCount, maxBackoffSeconds)));
    }
}
