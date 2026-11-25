package com.taskforge.api.scheduler.dto;

import java.time.Instant;
import java.time.OffsetDateTime;

public record SchedulePreviewTimeResponse(Instant utc, OffsetDateTime local) {
}
