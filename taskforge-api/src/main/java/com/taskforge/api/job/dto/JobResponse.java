package com.taskforge.api.job.dto;

import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobType;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.validation.SecretRedactor;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record JobResponse(
        UUID id,
        String name,
        JobType jobType,
        Map<String, Object> params,
        ScheduleKind scheduleKind,
        String cronExpression,
        Instant oneTimeAt,
        String timeZone,
        boolean enabled,
        int maxAttempts,
        int retryBackoffSeconds,
        int timeoutSeconds,
        Instant nextRunAt,
        UUID createdBy,
        UUID updatedBy,
        Instant createdAt,
        Instant updatedAt,
        Instant deletedAt,
        long version) {

    public static JobResponse from(Job job, SecretRedactor redactor) {
        return new JobResponse(
                job.getId(),
                job.getName(),
                job.getJobType(),
                redactor.redact(job.getParams()),
                job.getScheduleKind(),
                job.getCronExpression(),
                job.getOneTimeAt(),
                job.getTimeZone(),
                job.isEnabled(),
                job.getMaxAttempts(),
                job.getRetryBackoffSeconds(),
                job.getTimeoutSeconds(),
                job.getNextRunAt(),
                job.getCreatedBy(),
                job.getUpdatedBy(),
                job.getCreatedAt(),
                job.getUpdatedAt(),
                job.getDeletedAt(),
                job.getVersion());
    }
}
