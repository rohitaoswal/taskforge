package com.taskforge.worker.execution;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

public final class AbandonedThreadBudget {

    private final int maximum;
    private final AtomicInteger abandoned = new AtomicInteger();

    public AbandonedThreadBudget(int maximum) {
        if (maximum < 0) {
            throw new IllegalArgumentException("maximum must not be negative");
        }
        this.maximum = maximum;
    }

    public boolean tryReserve() {
        while (true) {
            int current = abandoned.get();
            if (current >= maximum) {
                return false;
            }
            if (abandoned.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void release() {
        abandoned.updateAndGet(value -> Math.max(0, value - 1));
    }

    public int abandonedCount() {
        return abandoned.get();
    }

    public int maximum() {
        return maximum;
    }

    public boolean exhausted() {
        return abandoned.get() >= maximum;
    }
}
