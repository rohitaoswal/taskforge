package com.taskforge.api.scheduler;

import com.taskforge.core.scheduling.CronNextRunCalculator;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SchedulerConfig {

    @Bean
    public CronNextRunCalculator cronNextRunCalculator(Clock clock) {
        return new CronNextRunCalculator(clock);
    }
}
