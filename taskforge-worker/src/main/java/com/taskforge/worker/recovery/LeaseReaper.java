package com.taskforge.worker.recovery;

import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.worker.config.WorkerProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

public final class LeaseReaper {

    private final RunReaper runReaper;
    private final WorkerRegistry workerRegistry;
    private final WorkerProperties properties;
    private final Clock clock;

    public LeaseReaper(
            RunReaper runReaper,
            WorkerRegistry workerRegistry,
            WorkerProperties properties,
            Clock clock) {
        this.runReaper = Objects.requireNonNull(runReaper, "runReaper must not be null");
        this.workerRegistry =
                Objects.requireNonNull(workerRegistry, "workerRegistry must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Outcome recoverOnce() {
        Instant now = clock.instant();
        Instant staleBefore =
                now.minus(properties.heartbeatInterval().multipliedBy(3));
        int staleWorkers = workerRegistry.markStaleWorkers(staleBefore, now);
        int recoveredRuns =
                runReaper.recoverExpired(
                        now, properties.reaperBatchSize(), properties.maxBackoffSeconds());
        return new Outcome(staleWorkers, recoveredRuns);
    }

    public record Outcome(int staleWorkers, int recoveredRuns) {
    }
}
