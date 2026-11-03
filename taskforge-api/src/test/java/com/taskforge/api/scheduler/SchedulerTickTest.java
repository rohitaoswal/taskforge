package com.taskforge.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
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
        SchedulerProperties defaults = new SchedulerProperties(null);
        assertEquals(100, defaults.batchSize());

        assertThrows(
                IllegalArgumentException.class,
                () -> new SchedulerProperties(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SchedulerProperties(1001));
    }
}
