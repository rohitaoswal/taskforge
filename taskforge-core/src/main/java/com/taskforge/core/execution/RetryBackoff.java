package com.taskforge.core.execution;

import java.time.Duration;

public final class RetryBackoff {

    private RetryBackoff() {
    }

    public static Duration delay(
            int retryBackoffSeconds, int attemptCount, int maxBackoffSeconds) {
        if (retryBackoffSeconds <= 0 || maxBackoffSeconds <= 0) {
            return Duration.ZERO;
        }
        double exponent = Math.max(0, attemptCount - 1);
        double rawSeconds = retryBackoffSeconds * Math.pow(2.0, exponent);
        long seconds = rawSeconds >= maxBackoffSeconds ? maxBackoffSeconds : (long) rawSeconds;
        return Duration.ofSeconds(seconds);
    }
}
