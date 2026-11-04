package com.taskforge.core.execution;

import java.util.Objects;

public record JobExecutionResult(String summary, String output) {

    public JobExecutionResult {
        Objects.requireNonNull(summary, "summary must not be null");
    }

    public static JobExecutionResult of(String summary) {
        return new JobExecutionResult(summary, null);
    }
}
