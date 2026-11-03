package com.taskforge.api.scheduler;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.scheduler")
public record SchedulerProperties(Integer batchSize) {

    public SchedulerProperties {
        if (batchSize == null) {
            batchSize = 100;
        }
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException(
                    "taskforge.scheduler.batch-size must be between 1 and 1000");
        }
    }
}
