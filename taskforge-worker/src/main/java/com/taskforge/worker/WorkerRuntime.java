package com.taskforge.worker;

import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.time.TimeSource;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.ActiveClaim;
import com.taskforge.worker.execution.AbandonedThreadBudget;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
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
    private final LeaseReaper leaseReaper;
    private final RunClaimer runClaimer;
    private final RunExecutionService executionService;
    private final ClaimRegistry claimRegistry;
    private final TimeSource timeSource;
    private final AbandonedThreadBudget abandonedThreadBudget;
    private final Object stateLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private volatile ScheduledExecutorService scheduler;
    private volatile ThreadPoolExecutor executionPool;
    private volatile ScheduledFuture<?> heartbeatFuture;
    private volatile ScheduledFuture<?> pollFuture;
    private volatile ScheduledFuture<?> reaperFuture;

    public WorkerRuntime(
            WorkerProperties properties,
            WorkerIdentity identity,
            WorkerRegistry workerRegistry,
            HeartbeatService heartbeatService,
            LeaseReaper leaseReaper,
            RunClaimer runClaimer,
            RunExecutionService executionService,
            ClaimRegistry claimRegistry,
            TimeSource timeSource) {
        this(
                properties,
                identity,
                workerRegistry,
                heartbeatService,
                leaseReaper,
                runClaimer,
                executionService,
                claimRegistry,
                timeSource,
                new AbandonedThreadBudget(properties.maxAbandonedThreads()));
    }

    public WorkerRuntime(
            WorkerProperties properties,
            WorkerIdentity identity,
            WorkerRegistry workerRegistry,
            HeartbeatService heartbeatService,
            LeaseReaper leaseReaper,
            RunClaimer runClaimer,
            RunExecutionService executionService,
            ClaimRegistry claimRegistry,
            TimeSource timeSource,
            AbandonedThreadBudget abandonedThreadBudget) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.identity = Objects.requireNonNull(identity, "identity must not be null");
        this.workerRegistry = Objects.requireNonNull(workerRegistry, "workerRegistry must not be null");
        this.heartbeatService =
                Objects.requireNonNull(heartbeatService, "heartbeatService must not be null");
        this.leaseReaper = Objects.requireNonNull(leaseReaper, "leaseReaper must not be null");
        this.runClaimer = Objects.requireNonNull(runClaimer, "runClaimer must not be null");
        this.executionService =
                Objects.requireNonNull(executionService, "executionService must not be null");
        this.claimRegistry =
                Objects.requireNonNull(claimRegistry, "claimRegistry must not be null");
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource must not be null");
        this.abandonedThreadBudget =
                Objects.requireNonNull(abandonedThreadBudget, "abandonedThreadBudget must not be null");
    }

    @Override
    public void start() {
        synchronized (stateLock) {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            heartbeatService.register();
            executionPool =
                    new ThreadPoolExecutor(
                            properties.concurrency(),
                            properties.concurrency(),
                            0L,
                            TimeUnit.MILLISECONDS,
                            new LinkedBlockingQueue<>(),
                            daemonThreadFactory("taskforge-worker-exec"));
            scheduler =
                    Executors.newScheduledThreadPool(3, daemonThreadFactory("taskforge-worker"));
            heartbeatFuture =
                    scheduler.scheduleWithFixedDelay(
                            this::safeHeartbeat,
                            0,
                            properties.heartbeatInterval().toMillis(),
                            TimeUnit.MILLISECONDS);
            pollFuture =
                    scheduler.scheduleWithFixedDelay(
                            this::safePoll,
                            0,
                            properties.pollInterval().toMillis(),
                            TimeUnit.MILLISECONDS);
            reaperFuture =
                    scheduler.scheduleWithFixedDelay(
                            this::safeRecover,
                            0,
                            properties.reaperInterval().toMillis(),
                            TimeUnit.MILLISECONDS);
        }
        log.info(
                "Worker {} started on {} (pid {})",
                identity.workerId(),
                identity.hostname(),
                identity.pid());
    }

    public void shutdown() {
        ScheduledFuture<?> heartbeat;
        ScheduledExecutorService scheduled;
        ThreadPoolExecutor pool;
        synchronized (stateLock) {
            if (!running.compareAndSet(true, false)) {
                return;
            }
            if (pollFuture != null) {
                pollFuture.cancel(false);
            }
            if (reaperFuture != null) {
                reaperFuture.cancel(false);
            }
            heartbeat = heartbeatFuture;
            scheduled = scheduler;
            pool = executionPool;
        }
        log.info(
                "Worker {} stopping; {} in-flight attempt(s)",
                identity.workerId(),
                inFlight.get());
        waitForInFlightToDrain();
        if (pool != null) {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                    pool.awaitTermination(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException exception) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (scheduled != null) {
            scheduled.shutdownNow();
            try {
                if (!scheduled.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Worker scheduler did not terminate within 5 seconds");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
        workerRegistry.markStopped(identity.workerId(), timeSource.now());
        log.info("Worker {} stopped", identity.workerId());
    }

    public WorkerIdentity identity() {
        return identity;
    }

    public boolean isAcceptingClaims() {
        return running.get() && !abandonedThreadBudget.exhausted();
    }

    public boolean isHealthy() {
        return running.get() && !abandonedThreadBudget.exhausted();
    }

    public int abandonedThreadCount() {
        return abandonedThreadBudget.abandonedCount();
    }

    public int maxAbandonedThreads() {
        return abandonedThreadBudget.maximum();
    }

    int inFlightCount() {
        return inFlight.get();
    }

    private void safeHeartbeat() {
        try {
            heartbeatService.heartbeatOnce();
        } catch (RuntimeException exception) {
            log.warn("Worker heartbeat failed: {}", exception.getClass().getSimpleName());
            log.debug("Worker heartbeat failure detail", exception);
        }
    }

    private void safePoll() {
        if (!running.get()) {
            return;
        }
        try {
            pollOnce();
        } catch (RuntimeException exception) {
            log.warn("Worker claim poll failed: {}", exception.getClass().getSimpleName());
            log.debug("Worker claim poll failure detail", exception);
        }
    }

    private void safeRecover() {
        if (!running.get()) {
            return;
        }
        try {
            leaseReaper.recoverOnce();
        } catch (RuntimeException exception) {
            log.warn("Worker lease recovery failed: {}", exception.getClass().getSimpleName());
            log.debug("Worker lease recovery failure detail", exception);
        }
    }

    void pollOnce() {
        synchronized (stateLock) {
            if (!running.get() || abandonedThreadBudget.exhausted()) {
                return;
            }
            int available = properties.concurrency() - inFlight.get();
            if (available <= 0) {
                return;
            }
            List<ClaimedRun> claimed;
            Instant claimNow = timeSource.now();
            try {
                claimed =
                        runClaimer.claim(
                                identity.workerId(),
                                available,
                                properties.leaseDuration(),
                                claimNow);
            } catch (RuntimeException exception) {
                log.warn("Worker claim failed: {}", exception.getClass().getSimpleName());
                log.debug("Worker claim failure detail", exception);
                return;
            }
            for (ClaimedRun run : claimed) {
                ActiveClaim active = new ActiveClaim(run, claimNow);
                claimRegistry.register(active);
                inFlight.incrementAndGet();
                try {
                    executionPool.execute(() -> runClaimed(run, active));
                } catch (RejectedExecutionException exception) {
                    claimRegistry.unregister(run.runId());
                    inFlight.decrementAndGet();
                    log.warn(
                            "Worker {} is stopping; claimed run {} will be recovered after its lease expires",
                            identity.workerId(),
                            run.runId());
                }
            }
        }
    }

    private void runClaimed(ClaimedRun run, ActiveClaim active) {
        try {
            active.bindToCurrentThread();
            executionService.execute(run, active);
        } catch (RuntimeException exception) {
            log.warn(
                    "Unhandled execution error for run {}: {}",
                    run.runId(),
                    exception.getClass().getSimpleName());
            log.debug("Execution error detail", exception);
        } finally {
            claimRegistry.unregister(run.runId());
            inFlight.decrementAndGet();
            synchronized (stateLock) {
                stateLock.notifyAll();
            }
        }
    }

    private void waitForInFlightToDrain() {
        List<ActiveClaim> activeClaims = claimRegistry.snapshot();
        long maxTimeoutSeconds =
                activeClaims.stream()
                        .mapToLong(claim -> claim.claimedRun().job().getTimeoutSeconds())
                        .max()
                        .orElse(0L);
        long deadlineNanos =
                System.nanoTime() + TimeUnit.SECONDS.toNanos(maxTimeoutSeconds + 5L);
        synchronized (stateLock) {
            while (inFlight.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                try {
                    long waitMillis =
                            Math.max(
                                    1L,
                                    Math.min(
                                            200L,
                                            TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    stateLock.wait(waitMillis);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (inFlight.get() > 0) {
            log.warn(
                    "Worker {} shutdown deadline reached with {} in-flight attempt(s); interrupting",
                    identity.workerId(),
                    inFlight.get());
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
