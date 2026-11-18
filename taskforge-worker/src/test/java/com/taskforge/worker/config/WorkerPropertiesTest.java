package com.taskforge.worker.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class WorkerPropertiesTest {

    @Test
    void appliesDefaults() {
        WorkerProperties properties =
                new WorkerProperties(
                        null, null, null, null, null, null, null, null, null, null, null);

        assertTrue(properties.enabled());
        assertEquals(Duration.ofSeconds(2), properties.pollInterval());
        assertEquals(1, properties.concurrency());
        assertEquals(Duration.ofSeconds(10), properties.heartbeatInterval());
        assertEquals(30, properties.leaseSeconds());
        assertEquals(Duration.ofSeconds(30), properties.leaseDuration());
        assertEquals(Duration.ofSeconds(5), properties.reaperInterval());
        assertEquals(20, properties.reaperBatchSize());
        assertEquals(3600, properties.maxBackoffSeconds());
        assertEquals(10, properties.maxAbandonedThreads());
        assertEquals("0.1.0-SNAPSHOT", properties.version());
        assertEquals(Duration.ofSeconds(30), properties.heartbeatStaleAfter());
    }

    @Test
    void rejectsInvalidTuning() {
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ZERO, 1, Duration.ofSeconds(1), 5));
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ofSeconds(1), 0, Duration.ofSeconds(1), 5));
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ofSeconds(1), 65, Duration.ofSeconds(1), 5));
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ofSeconds(1), 1, Duration.ZERO, 5));
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ofSeconds(1), 1, Duration.ofSeconds(1), 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> properties(Duration.ofSeconds(1), 1, Duration.ofSeconds(30), 30));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new WorkerProperties(
                                true,
                                Duration.ofSeconds(1),
                                1,
                                Duration.ofSeconds(1),
                                5,
                                Duration.ofSeconds(1),
                                20,
                                3600,
                                10,
                                "test",
                                Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new WorkerProperties(
                                true,
                                Duration.ofSeconds(1),
                                1,
                                Duration.ofSeconds(10),
                                30,
                                Duration.ofSeconds(1),
                                20,
                                3600,
                                10,
                                "test",
                                Duration.ofSeconds(10)));
    }

    private static WorkerProperties properties(
            Duration poll, int concurrency, Duration heartbeat, int leaseSeconds) {
        return new WorkerProperties(
                true, poll, concurrency, heartbeat, leaseSeconds, Duration.ofSeconds(1), 20, 3600, 10,
                "test", Duration.ofSeconds(30));
    }
}
