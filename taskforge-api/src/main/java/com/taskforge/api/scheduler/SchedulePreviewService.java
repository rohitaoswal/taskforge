package com.taskforge.api.scheduler;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.scheduler.dto.SchedulePreviewResponse;
import com.taskforge.api.scheduler.dto.SchedulePreviewTimeResponse;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.scheduling.CronNextRunCalculator;
import com.taskforge.core.validation.JobConfigurationValidator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SchedulePreviewService {

    private final JobConfigurationValidator configurationValidator;
    private final CronNextRunCalculator calculator;
    private final Clock clock;

    public SchedulePreviewService(
            JobConfigurationValidator configurationValidator,
            CronNextRunCalculator calculator,
            Clock clock) {
        this.configurationValidator = configurationValidator;
        this.calculator = calculator;
        this.clock = clock;
    }

    public SchedulePreviewResponse preview(
            String cronExpression, String timeZone, int requestedCount) {
        if (requestedCount < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PREVIEW_COUNT",
                    "Preview count must be at least 1");
        }
        JobConfigurationValidator.CronSchedule schedule =
                configurationValidator.validateCronSchedule(
                        cronExpression, timeZone, clock.instant());
        int count = Math.min(requestedCount, CronNextRunCalculator.MAX_PREVIEW_COUNT);
        List<Instant> instants =
                calculator.preview(
                        ScheduleKind.CRON,
                        schedule.cronExpression(),
                        null,
                        schedule.timeZone(),
                        count);
        ZoneId zone = ZoneId.of(schedule.timeZone());
        List<SchedulePreviewTimeResponse> times =
                instants.stream()
                        .map(
                                instant ->
                                        new SchedulePreviewTimeResponse(
                                                instant,
                                                instant.atZone(zone).toOffsetDateTime()))
                        .toList();
        return new SchedulePreviewResponse(schedule.timeZone(), times);
    }
}
