package com.taskforge.api.scheduler;

import com.taskforge.core.scheduling.CronNextRunCalculator;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.scheduling.RunMaterializer;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerConfig {

    @Bean
    public CronNextRunCalculator cronNextRunCalculator(Clock clock) {
        return new CronNextRunCalculator(clock);
    }

    @Bean
    public RunMaterializer runMaterializer(
            JobRepository jobRepository,
            JobRunRepository jobRunRepository,
            CronNextRunCalculator cronNextRunCalculator,
            Clock clock,
            SchedulerProperties schedulerProperties) {
        return new RunMaterializer(
                jobRepository,
                jobRunRepository,
                cronNextRunCalculator,
                clock,
                schedulerProperties.misfireGrace());
    }
}
