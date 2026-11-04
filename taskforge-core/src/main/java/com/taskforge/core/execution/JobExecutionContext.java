package com.taskforge.core.execution;

import com.taskforge.core.model.JobType;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record JobExecutionContext(
        UUID runId,
        UUID jobId,
        int attemptNo,
        JobType jobType,
        Map<String, Object> params,
        int timeoutSeconds,
        JobLogger logger) {

    public JobExecutionContext {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        Objects.requireNonNull(jobType, "jobType must not be null");
        Objects.requireNonNull(logger, "logger must not be null");
        if (attemptNo < 1) {
            throw new IllegalArgumentException("attemptNo must be at least 1");
        }
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("timeoutSeconds must be at least 1");
        }
        params =
                params == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(params));
    }
}
