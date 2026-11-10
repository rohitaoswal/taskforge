package com.taskforge.worker.recovery;

import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.time.TimeSource;
import com.taskforge.worker.config.WorkerProperties;
import java.time.Instant;
import java.util.Objects;

public final class LeaseReaper {

    private final RunReaper runReaper;
    private final WorkerRegistry workerRegistry;
    private final WorkerProperties properties;
    private final TimeSource timeSource;

    public LeaseReaper(
            RunReaper runReaper,
            WorkerRegistry workerRegistry,
            WorkerProperties properties,
            TimeSource timeSource) {
        this.runReaper = Objects.requireNonNull(runReaper, "runReaper must not be null");
        this.workerRegistry =
                Objects.requireNonNull(workerRegistry, "workerRegistry must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource must not be null");
    }

    public Outcome recoverOnce() {
        Instant now = timeSource.now();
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
