package com.taskforge.core.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

class JobTypeTest {

    @Test
    void containsExactlyTheApprovedJobTypes() {
        assertArrayEquals(
                new JobType[] {JobType.HTTP, JobType.EMAIL, JobType.REPORT}, JobType.values());
    }
}
