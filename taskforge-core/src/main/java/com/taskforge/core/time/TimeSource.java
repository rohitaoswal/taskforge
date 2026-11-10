package com.taskforge.core.time;

import java.time.Instant;

@FunctionalInterface
public interface TimeSource {

    Instant now();
}
