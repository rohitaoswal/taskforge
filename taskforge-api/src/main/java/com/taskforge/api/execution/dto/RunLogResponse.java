package com.taskforge.api.execution.dto;

import com.taskforge.core.model.LogLevel;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.UUID;

public record RunLogResponse(
        long id,
        UUID runId,
        long attemptId,
        Instant ts,
        LogLevel level,
        String message) {

    public static RunLogResponse from(RunLog log, SecretRedactor redactor) {
        return new RunLogResponse(
                log.getId(),
                log.getRunId(),
                log.getAttemptId(),
                log.getTs(),
                log.getLevel(),
                redactor.redactText(log.getMessage()));
    }
}
