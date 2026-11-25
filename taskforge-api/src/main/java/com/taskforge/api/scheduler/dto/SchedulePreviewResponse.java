package com.taskforge.api.scheduler.dto;

import java.util.List;

public record SchedulePreviewResponse(
        String timeZone, List<SchedulePreviewTimeResponse> nextRunTimes) {
}
