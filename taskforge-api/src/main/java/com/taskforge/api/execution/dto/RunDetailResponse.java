package com.taskforge.api.execution.dto;

import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.RunState;
import com.taskforge.core.model.TriggerKind;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RunDetailResponse(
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
        Instant updatedAt,
        String resultSummary,
        String resultOutputPreview,
        boolean resultOutputAvailable,
        String errorMessage,
        List<RunAttemptResponse> attempts) {

    public static final int MAX_OUTPUT_PREVIEW_LINES = 50;
    public static final int MAX_OUTPUT_PREVIEW_CHARS = 8192;

    public static RunDetailResponse from(
            JobRun run, List<JobRunAttempt> attempts, SecretRedactor redactor) {
        String redactedOutput = redactor.redactText(run.getResultOutput());
        boolean outputAvailable = redactedOutput != null && !redactedOutput.isEmpty();
        return new RunDetailResponse(
                run.getId(),
                run.getJobId(),
                run.getTriggerKind(),
                run.getScheduledFor(),
                run.getState(),
                run.getAttemptCount(),
                run.getMaxAttempts(),
                run.getNextAttemptAt(),
                run.getStartedAt(),
                run.getFinishedAt(),
                run.getCreatedAt(),
                run.getUpdatedAt(),
                redactor.redactText(run.getResultSummary()),
                outputAvailable ? preview(redactedOutput) : null,
                outputAvailable,
                redactor.redactText(run.getErrorMessage()),
                attempts.stream()
                        .map(attempt -> RunAttemptResponse.from(attempt, redactor))
                        .toList());
    }

    private static String preview(String output) {
        int cut = output.length();
        int lineBreaks = 0;
        for (int index = 0; index < output.length(); index++) {
            if (output.charAt(index) == '\n') {
                lineBreaks++;
                if (lineBreaks == MAX_OUTPUT_PREVIEW_LINES) {
                    cut = index + 1;
                    break;
                }
            }
        }
        String limited = output.substring(0, Math.min(cut, output.length()));
        if (limited.length() > MAX_OUTPUT_PREVIEW_CHARS) {
            limited = limited.substring(0, MAX_OUTPUT_PREVIEW_CHARS);
        }
        return limited;
    }
}
