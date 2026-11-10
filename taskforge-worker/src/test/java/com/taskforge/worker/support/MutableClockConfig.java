package com.taskforge.worker.support;

import com.taskforge.core.time.ClockTimeSource;
import com.taskforge.core.time.TimeSource;
import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
public class MutableClockConfig {

    public static final Instant INITIAL = Instant.parse("2026-12-22T10:00:00Z");

    @Bean
    @Primary
    public MutableClock mutableClock() {
        return new MutableClock(INITIAL);
    }

    @Bean
    @Primary
    public TimeSource testTimeSource(MutableClock clock) {
        return new ClockTimeSource(clock);
    }
}
