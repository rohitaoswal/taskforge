package com.taskforge.worker;

import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.heartbeat.HeartbeatService;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public class WorkerRuntime implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerRuntime.class);

    private final WorkerProperties properties;
    private final WorkerIdentity identity;
    private final WorkerRegistry workerRegistry;
    private final HeartbeatService heartbeatService;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> heartbeatFuture;

    public WorkerRuntime(
            WorkerProperties properties,
            WorkerIdentity identity,
            WorkerRegistry workerRegistry,
            HeartbeatService heartbeatService,
            Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.identity = Objects.requireNonNull(identity, "identity must not be null");
        this.workerRegistry = Objects.requireNonNull(workerRegistry, "workerRegistry must not be null");
        this.heartbeatService =
                Objects.requireNonNull(heartbeatService, "heartbeatService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        heartbeatService.register();
        scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        daemonThreadFactory("taskforge-worker-heartbeat"));
        heartbeatFuture =
                scheduler.scheduleWithFixedDelay(
                        this::safeHeartbeat,
                        0,
                        properties.heartbeatInterval().toMillis(),
                        TimeUnit.MILLISECONDS);
        log.info("Worker {} started on {} (pid {})", identity.workerId(), identity.hostname(), identity.pid());
    }

    public void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            try {
                if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Worker scheduler did not terminate within 5 seconds");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
        workerRegistry.markStopped(identity.workerId(), clock.instant());
        log.info("Worker {} stopped", identity.workerId());
    }

    public WorkerIdentity identity() {
        return identity;
    }

    public boolean isAcceptingClaims() {
        return running.get();
    }

    private void safeHeartbeat() {
        try {
            heartbeatService.heartbeatOnce();
        } catch (RuntimeException exception) {
            log.warn("Worker heartbeat failed: {}", exception.getClass().getSimpleName());
            log.debug("Worker heartbeat failure detail", exception);
        }
    }

    @Override
    public void stop(Runnable callback) {
        shutdown();
        callback.run();
    }

    @Override
    public void stop() {
        shutdown();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isAutoStartup() {
        return properties.enabled();
    }

    @Override
    public int getPhase() {
        return 0;
    }

    public static ThreadFactory daemonThreadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }
}
