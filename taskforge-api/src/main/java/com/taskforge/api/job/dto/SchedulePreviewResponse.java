package com.taskforge.api.job.dto;

import com.taskforge.core.model.ScheduleKind;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record SchedulePreviewResponse(
        UUID jobId,
        ScheduleKind scheduleKind,
        String timeZone,
        List<Instant> nextRunTimes) {
}
