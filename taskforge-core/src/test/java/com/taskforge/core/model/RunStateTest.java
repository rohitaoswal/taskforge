package com.taskforge.core.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RunStateTest {

    @Test
    void containsExactlyTheApprovedRunStates() {
        assertArrayEquals(
                new RunState[] {
                    RunState.PENDING,
                    RunState.RUNNING,
                    RunState.SUCCEEDED,
                    RunState.RETRY_WAIT,
                    RunState.DEAD
                },
                RunState.values());
    }

    @Test
    void onlySucceededAndDeadAreTerminal() {
        assertFalse(RunState.PENDING.isTerminal());
        assertFalse(RunState.RUNNING.isTerminal());
        assertFalse(RunState.RETRY_WAIT.isTerminal());
        assertTrue(RunState.SUCCEEDED.isTerminal());
        assertTrue(RunState.DEAD.isTerminal());
    }
}
