package com.taskforge.worker.execution;

import com.taskforge.core.execution.JobLogger;
import com.taskforge.core.model.LogLevel;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class BufferedJobLogger implements JobLogger {

    private final Clock clock;
    private final List<Entry> entries = new CopyOnWriteArrayList<>();

    public BufferedJobLogger(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void info(String message) {
        add(LogLevel.INFO, message);
    }

    @Override
    public void warn(String message) {
        add(LogLevel.WARN, message);
    }

    @Override
    public void error(String message) {
        add(LogLevel.ERROR, message);
    }

    public List<Entry> snapshot() {
        return List.copyOf(entries);
    }

    private void add(LogLevel level, String message) {
        entries.add(new Entry(clock.instant(), level, message == null ? "" : message));
    }

    public record Entry(Instant timestamp, LogLevel level, String message) {
    }
}
