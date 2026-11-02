package com.taskforge.core.scheduling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.model.ScheduleKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class CronNextRunCalculatorTest {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    private final CronNextRunCalculator calculator =
            new CronNextRunCalculator(Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void calculatesNextRunForCronOnceAndManual() {
        assertEquals(
                Instant.parse("2026-12-22T07:30:00Z"),
                calculator.nextRunAt(
                        ScheduleKind.CRON, "0 30 2 * * *", null, "America/New_York"));

        Instant oneTime = NOW.plusSeconds(3600);
        assertEquals(
                oneTime,
                calculator.nextRunAt(ScheduleKind.ONCE, null, oneTime, "UTC"));
        assertNull(calculator.nextRunAt(ScheduleKind.MANUAL, null, null, "UTC"));
    }

    @Test
    void springForwardGapOccurrenceShiftsForwardAndRunsOnce() {
        // 2026-03-08 02:30 does not exist in New York (02:00 -> 03:00).
        Instant beforeGap = Instant.parse("2026-03-08T06:00:00Z");
        Instant first =
                CronNextRunCalculator.nextCronAfter(
                        "0 30 2 * * *", "America/New_York", beforeGap);
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), first);

        Instant second =
                CronNextRunCalculator.nextCronAfter(
                        "0 30 2 * * *", "America/New_York", first);
        assertEquals(Instant.parse("2026-03-09T06:30:00Z"), second);
    }

    @Test
    void fallBackOverlapOccurrenceRunsOnceAtTheEarlierInstant() {
        // 2026-11-01 01:30 occurs twice in New York (02:00 -> 01:00).
        Instant beforeOverlap = Instant.parse("2026-11-01T04:00:00Z");
        Instant first =
                CronNextRunCalculator.nextCronAfter(
                        "0 30 1 * * *", "America/New_York", beforeOverlap);
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), first);

        Instant second =
                CronNextRunCalculator.nextCronAfter(
                        "0 30 1 * * *", "America/New_York", first);
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), second);

        assertEquals(
                Instant.parse("2026-11-02T06:30:00Z"),
                CronNextRunCalculator.nextCronAfter(
                        "0 30 1 * * *",
                        "America/New_York",
                        Instant.parse("2026-11-01T06:00:00Z")));

        assertEquals(
                Instant.parse("2026-11-01T07:00:00Z"),
                CronNextRunCalculator.nextCronAfter(
                        "* * * * * *",
                        "America/New_York",
                        Instant.parse("2026-11-01T06:00:00Z")));
    }

    @Test
    void previewReturnsOrderedFutureOccurrencesAndEmptyForManual() {
        List<Instant> times =
                calculator.preview(ScheduleKind.CRON, "0 0 * * * *", null, "UTC", 3);
        assertEquals(
                List.of(
                        Instant.parse("2026-12-21T11:00:00Z"),
                        Instant.parse("2026-12-21T12:00:00Z"),
                        Instant.parse("2026-12-21T13:00:00Z")),
                times);

        assertTrue(
                calculator
                        .preview(ScheduleKind.MANUAL, null, null, "UTC", 3)
                        .isEmpty());
        assertEquals(
                List.of(NOW.plusSeconds(3600)),
                calculator.preview(
                        ScheduleKind.ONCE, null, NOW.plusSeconds(3600), "UTC", 3));
        assertTrue(
                calculator
                        .preview(
                                ScheduleKind.ONCE,
                                null,
                                NOW.minusSeconds(1),
                                "UTC",
                                3)
                        .isEmpty());
    }
}
