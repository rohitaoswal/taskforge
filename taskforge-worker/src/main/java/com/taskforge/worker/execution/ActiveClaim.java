package com.taskforge.worker.execution;

import com.taskforge.core.execution.ClaimedRun;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ActiveClaim {

    private final ClaimedRun claimedRun;
    private final Instant startedAt;
    private final AtomicBoolean claimLost = new AtomicBoolean(false);
    private volatile Thread ownerThread;

    public ActiveClaim(ClaimedRun claimedRun, Instant startedAt) {
        this.claimedRun = Objects.requireNonNull(claimedRun, "claimedRun must not be null");
        this.startedAt = Objects.requireNonNull(startedAt, "startedAt must not be null");
    }

    public ClaimedRun claimedRun() {
        return claimedRun;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public void bindToCurrentThread() {
        this.ownerThread = Thread.currentThread();
    }

    public void markClaimLost() {
        claimLost.set(true);
        Thread thread = ownerThread;
        if (thread != null) {
            thread.interrupt();
        }
    }

    public boolean isClaimLost() {
        return claimLost.get();
    }
}
