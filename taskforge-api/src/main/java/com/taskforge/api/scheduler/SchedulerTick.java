package com.taskforge.api.scheduler;

import com.taskforge.core.scheduling.MaterializationOutcome;
import com.taskforge.core.scheduling.RunMaterializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
        name = "taskforge.scheduler.tick-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SchedulerTick {

    private static final Logger log = LoggerFactory.getLogger(SchedulerTick.class);

    private final RunMaterializer runMaterializer;
    private final SchedulerProperties properties;

    public SchedulerTick(RunMaterializer runMaterializer, SchedulerProperties properties) {
        this.runMaterializer = runMaterializer;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${taskforge.scheduler.tick-interval-ms:2000}")
    public void tick() {
        try {
            MaterializationOutcome outcome =
                    runMaterializer.materializeDueJobs(properties.batchSize());
            if (outcome.runsCreated() > 0) {
                log.info(
                        "Scheduler materialized {} run(s) from {} due job(s)",
                        outcome.runsCreated(),
                        outcome.dueJobs());
            }
        } catch (RuntimeException exception) {
            log.warn("Scheduler tick failed: {}", exception.getClass().getSimpleName());
            log.debug("Scheduler tick failure detail", exception);
        }
    }
}
