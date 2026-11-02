package com.taskforge.api.scheduler;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.scheduler")
public record SchedulerProperties(Duration misfireGrace, Integer batchSize) {

    public SchedulerProperties {
        if (misfireGrace == null) {
            misfireGrace = Duration.ofSeconds(10);
        }
        if (misfireGrace.isNegative()) {
            throw new IllegalArgumentException(
                    "taskforge.scheduler.misfire-grace must not be negative");
        }
        if (batchSize == null) {
            batchSize = 100;
        }
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException(
                    "taskforge.scheduler.batch-size must be between 1 and 1000");
        }
    }
}
