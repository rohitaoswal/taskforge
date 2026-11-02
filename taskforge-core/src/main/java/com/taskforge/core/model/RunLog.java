package com.taskforge.core.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "run_log")
public class RunLog {

    public static final int MAX_MESSAGE_BYTES = 16_384;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false, updatable = false)
    private UUID runId;

    @Column(name = "attempt_id", nullable = false, updatable = false)
    private Long attemptId;

    @Column(name = "ts", nullable = false, updatable = false)
    private Instant ts;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private LogLevel level;

    @Column(nullable = false, columnDefinition = "text")
    private String message;

    protected RunLog() {
    }

    public static RunLog record(
            UUID runId, Long attemptId, Instant ts, LogLevel level, String message) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(attemptId, "attemptId must not be null");
        Objects.requireNonNull(ts, "ts must not be null");
        Objects.requireNonNull(level, "level must not be null");
        Objects.requireNonNull(message, "message must not be null");
        if (message.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("message exceeds 16 KiB UTF-8");
        }

        RunLog log = new RunLog();
        log.runId = runId;
        log.attemptId = attemptId;
        log.ts = ts;
        log.level = level;
        log.message = message;
        return log;
    }

    public Long getId() {
        return id;
    }

    public UUID getRunId() {
        return runId;
    }

    public Long getAttemptId() {
        return attemptId;
    }

    public Instant getTs() {
        return ts;
    }

    public LogLevel getLevel() {
        return level;
    }

    public String getMessage() {
        return message;
    }
}
