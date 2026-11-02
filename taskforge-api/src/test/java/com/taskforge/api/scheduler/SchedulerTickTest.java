package com.taskforge.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

class SchedulerTickTest {

    @Test
    void tickIsScheduledOnAFixedDelay() throws Exception {
        Method tick = SchedulerTick.class.getMethod("tick");
        Scheduled scheduled = tick.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals("${taskforge.scheduler.tick-interval-ms:2000}", scheduled.fixedDelayString());
    }

    @Test
    void propertiesDefaultAndValidateSchedulerTuning() {
        SchedulerProperties defaults = new SchedulerProperties(null, null);
        assertEquals(Duration.ofSeconds(10), defaults.misfireGrace());
        assertEquals(100, defaults.batchSize());

        assertThrows(
                IllegalArgumentException.class,
                () -> new SchedulerProperties(Duration.ofSeconds(-1), 10));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SchedulerProperties(Duration.ZERO, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SchedulerProperties(Duration.ZERO, 1001));
    }
}
