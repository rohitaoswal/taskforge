package com.taskforge.core.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

class ScheduleKindTest {

    @Test
    void containsExactlyTheApprovedScheduleKinds() {
        assertArrayEquals(
                new ScheduleKind[] {ScheduleKind.CRON, ScheduleKind.ONCE, ScheduleKind.MANUAL},
                ScheduleKind.values());
    }
}
