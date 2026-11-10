package com.taskforge.core.time;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

public final class ClockTimeSource implements TimeSource {

    private final Clock clock;

    public ClockTimeSource(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public Instant now() {
        return clock.instant();
    }
}
