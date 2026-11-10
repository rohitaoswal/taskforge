package com.taskforge.worker.execution;

import com.taskforge.core.execution.JobLogger;
import com.taskforge.core.model.LogLevel;
import com.taskforge.core.time.ClockTimeSource;
import com.taskforge.core.time.TimeSource;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class BufferedJobLogger implements JobLogger {

    private static final int MAX_ENTRIES = 1000;

    private final TimeSource timeSource;
    private final List<Entry> entries = new ArrayList<>();
    private boolean truncated;

    public BufferedJobLogger(Clock clock) {
        this(new ClockTimeSource(clock));
    }

    public BufferedJobLogger(TimeSource timeSource) {
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource must not be null");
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

    public synchronized List<Entry> snapshot() {
        return List.copyOf(entries);
    }

    private synchronized void add(LogLevel level, String message) {
        if (entries.size() >= MAX_ENTRIES) {
            if (!truncated) {
                truncated = true;
                entries.add(
                        new Entry(
                                timeSource.now(),
                                LogLevel.WARN,
                                "Additional log lines were truncated"));
            }
            return;
        }
        entries.add(new Entry(timeSource.now(), level, message == null ? "" : message));
    }

    public record Entry(Instant timestamp, LogLevel level, String message) {
    }
}
