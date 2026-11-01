package com.taskforge.core.validation;

import com.taskforge.core.model.JobType;
import com.taskforge.core.model.ScheduleKind;
import java.time.Instant;
import java.util.Map;

public record ValidatedJobConfiguration(
        JobType jobType,
        Map<String, Object> params,
        ScheduleKind scheduleKind,
        String cronExpression,
        Instant oneTimeAt,
        String timeZone,
        Instant nextRunAt) {
}
