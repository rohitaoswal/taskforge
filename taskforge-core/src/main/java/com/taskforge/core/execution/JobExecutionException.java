package com.taskforge.core.execution;

public class JobExecutionException extends Exception {

    private final boolean retryable;

    public JobExecutionException(String message) {
        this(message, null, true);
    }

    public JobExecutionException(String message, Throwable cause) {
        this(message, cause, true);
    }

    public JobExecutionException(String message, boolean retryable) {
        this(message, null, retryable);
    }

    public JobExecutionException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public static JobExecutionException nonRetryable(String message) {
        return new JobExecutionException(message, null, false);
    }

    public static JobExecutionException nonRetryable(String message, Throwable cause) {
        return new JobExecutionException(message, cause, false);
    }
}
