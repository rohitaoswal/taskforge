package com.taskforge.core.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "job_run_attempt")
public class JobRunAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false, updatable = false)
    private UUID runId;

    @Column(name = "attempt_no", nullable = false, updatable = false)
    private int attemptNo;

    @Column(name = "worker_id", nullable = false, updatable = false)
    private UUID workerId;

    @Column(name = "claim_token", nullable = false, unique = true, updatable = false)
    private UUID claimToken;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AttemptStatus status;

    @Column(name = "started_at", nullable = false, updatable = false)
    private Instant startedAt;

    @Column(name = "heartbeat_at", nullable = false)
    private Instant heartbeatAt;

    @Column(name = "lease_expires_at", nullable = false)
    private Instant leaseExpiresAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "error_message", columnDefinition = "text")
    private String errorMessage;

    protected JobRunAttempt() {
    }

    public static JobRunAttempt started(
            UUID runId,
            int attemptNo,
            UUID workerId,
            UUID claimToken,
            Instant startedAt,
            Instant leaseExpiresAt) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(claimToken, "claimToken must not be null");
        Objects.requireNonNull(startedAt, "startedAt must not be null");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt must not be null");
        if (attemptNo < 1) {
            throw new IllegalArgumentException("attemptNo must be at least 1");
        }
        if (leaseExpiresAt.isBefore(startedAt)) {
            throw new IllegalArgumentException("leaseExpiresAt must not precede startedAt");
        }

        JobRunAttempt attempt = new JobRunAttempt();
        attempt.runId = runId;
        attempt.attemptNo = attemptNo;
        attempt.workerId = workerId;
        attempt.claimToken = claimToken;
        attempt.status = AttemptStatus.RUNNING;
        attempt.startedAt = startedAt;
        attempt.heartbeatAt = startedAt;
        attempt.leaseExpiresAt = leaseExpiresAt;
        return attempt;
    }

    public Long getId() {
        return id;
    }

    public UUID getRunId() {
        return runId;
    }

    public int getAttemptNo() {
        return attemptNo;
    }

    public UUID getWorkerId() {
        return workerId;
    }

    public UUID getClaimToken() {
        return claimToken;
    }

    public AttemptStatus getStatus() {
        return status;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getHeartbeatAt() {
        return heartbeatAt;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public String getErrorMessage() {
        return errorMessage;
    }
}
