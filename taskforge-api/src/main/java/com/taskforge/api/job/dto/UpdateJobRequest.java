package com.taskforge.api.job.dto;

import com.taskforge.core.model.JobType;
import com.taskforge.core.model.ScheduleKind;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;

public record UpdateJobRequest(
        @NotBlank(message = "Name is required")
                @Size(max = 120, message = "Name must be at most 120 characters")
                String name,
        @NotNull(message = "Job type is required") JobType jobType,
        @NotNull(message = "Parameters are required") Map<String, Object> params,
        @NotNull(message = "Schedule kind is required") ScheduleKind scheduleKind,
        @Size(max = 120, message = "Cron expression must be at most 120 characters")
                String cronExpression,
        Instant oneTimeAt,
        @NotBlank(message = "Time zone is required")
                @Size(max = 64, message = "Time zone must be at most 64 characters")
                String timeZone,
        @Min(value = 1, message = "maxAttempts must be at least 1")
                @Max(value = 100, message = "maxAttempts must be at most 100")
                Integer maxAttempts,
        @Min(value = 0, message = "retryBackoffSeconds must not be negative")
                @Max(value = 2_592_000, message = "retryBackoffSeconds is too large")
                Integer retryBackoffSeconds,
        @Min(value = 1, message = "timeoutSeconds must be at least 1")
                @Max(value = 86_400, message = "timeoutSeconds is too large")
                Integer timeoutSeconds,
        @NotNull(message = "Version is required") Long version) {

    @Override
    public String toString() {
        return "UpdateJobRequest[params=[redacted]]";
    }
}
