package com.taskforge.worker.execution;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.execution.RetryDecision;
import com.taskforge.core.execution.RetryPolicy;
import com.taskforge.core.execution.Utf8Text;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.time.ClockTimeSource;
import com.taskforge.core.time.TimeSource;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.handler.JobHandlerRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RunExecutionService {

    private static final Logger log = LoggerFactory.getLogger(RunExecutionService.class);

    static final int MAX_LOG_MESSAGE_BYTES = 16 * 1024;
    static final int MAX_OUTPUT_BYTES = 1024 * 1024;
    private static final int MAX_SUMMARY_BYTES = 1024;
    private static final int MAX_ERROR_BYTES = 4096;

    private final JobHandlerRegistry handlerRegistry;
    private final RunCompletion runCompletion;
    private final RunLogRepository runLogRepository;
    private final SecretRedactor secretRedactor;
    private final ClaimRegistry claimRegistry;
    private final TimeSource timeSource;
    private final int maxBackoffSeconds;
    private final AbandonedThreadBudget abandonedThreadBudget;

    public RunExecutionService(
            JobHandlerRegistry handlerRegistry,
            RunCompletion runCompletion,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor,
            ClaimRegistry claimRegistry,
            Clock clock,
            int maxBackoffSeconds) {
        this(
                handlerRegistry,
                runCompletion,
                runLogRepository,
                secretRedactor,
                claimRegistry,
                new ClockTimeSource(clock),
                maxBackoffSeconds,
                new AbandonedThreadBudget(10));
    }

    public RunExecutionService(
            JobHandlerRegistry handlerRegistry,
            RunCompletion runCompletion,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor,
            ClaimRegistry claimRegistry,
            TimeSource timeSource,
            int maxBackoffSeconds) {
        this(
                handlerRegistry,
                runCompletion,
                runLogRepository,
                secretRedactor,
                claimRegistry,
                timeSource,
                maxBackoffSeconds,
                new AbandonedThreadBudget(10));
    }

    public RunExecutionService(
            JobHandlerRegistry handlerRegistry,
            RunCompletion runCompletion,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor,
            ClaimRegistry claimRegistry,
            TimeSource timeSource,
            int maxBackoffSeconds,
            AbandonedThreadBudget abandonedThreadBudget) {
        this.handlerRegistry =
                Objects.requireNonNull(handlerRegistry, "handlerRegistry must not be null");
        this.runCompletion = Objects.requireNonNull(runCompletion, "runCompletion must not be null");
        this.runLogRepository =
                Objects.requireNonNull(runLogRepository, "runLogRepository must not be null");
        this.secretRedactor = Objects.requireNonNull(secretRedactor, "secretRedactor must not be null");
        this.claimRegistry =
                Objects.requireNonNull(claimRegistry, "claimRegistry must not be null");
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource must not be null");
        this.maxBackoffSeconds = maxBackoffSeconds;
        this.abandonedThreadBudget =
                Objects.requireNonNull(abandonedThreadBudget, "abandonedThreadBudget must not be null");
    }

    public void execute(ClaimedRun claim, ActiveClaim active) {
        Objects.requireNonNull(claim, "claim must not be null");
        Objects.requireNonNull(active, "active must not be null");
        BufferedJobLogger logger = new BufferedJobLogger(timeSource);
        Job job = claim.job();
        logger.info(
                "Starting attempt "
                        + claim.attemptNo()
                        + " for "
                        + job.getJobType()
                        + " job "
                        + job.getName());
        JobExecutionContext context =
                new JobExecutionContext(
                        claim.runId(),
                        claim.jobId(),
                        claim.attemptNo(),
                        job.getJobType(),
                        job.getParams(),
                        job.getTimeoutSeconds(),
                        logger);
        JobHandler handler;
        try {
            handler = handlerRegistry.handlerFor(job.getJobType());
        } catch (RuntimeException exception) {
            claimRegistry.unregister(claim.runId());
            finishFailure(
                    claim,
                    active,
                    AttemptStatus.FAILED,
                    false,
                    describe(exception),
                    logger,
                    timeSource.now());
            return;
        }

        Object abandonLock = new Object();
        AtomicBoolean abandoned = new AtomicBoolean(false);
        AtomicBoolean handlerFinished = new AtomicBoolean(false);
        FutureTask<JobExecutionResult> task =
                new FutureTask<>(
                        () -> {
                            try {
                                return handler.execute(context);
                            } finally {
                                synchronized (abandonLock) {
                                    handlerFinished.set(true);
                                    if (abandoned.compareAndSet(true, false)) {
                                        abandonedThreadBudget.release();
                                    }
                                }
                            }
                        });
        Thread handlerThread =
                Thread.ofPlatform()
                        .daemon()
                        .name("taskforge-handler-" + claim.runId() + "-" + claim.attemptNo())
                        .unstarted(task);
        handlerThread.start();
        try {
            JobExecutionResult result = task.get(job.getTimeoutSeconds(), TimeUnit.SECONDS);
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding result for lost claim on run {}", claim.runId());
                return;
            }
            completeSuccess(claim, active, result, logger);
        } catch (TimeoutException exception) {
            task.cancel(true);
            handlerThread.interrupt();
            synchronized (abandonLock) {
                if (!handlerFinished.get()) {
                    if (abandonedThreadBudget.tryReserve()) {
                        abandoned.set(true);
                    } else {
                        log.warn(
                                "Abandoned handler thread budget is exhausted; run {} attempt {} remains alive after timeout",
                                claim.runId(),
                                claim.attemptNo());
                    }
                }
            }
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding timeout for lost claim on run {}", claim.runId());
                return;
            }
            finishFailure(
                    claim,
                    active,
                    AttemptStatus.TIMED_OUT,
                    true,
                    "Attempt timed out after " + job.getTimeoutSeconds() + "s",
                    logger,
                    timeSource.now());
        } catch (InterruptedException exception) {
            task.cancel(true);
            handlerThread.interrupt();
            claimRegistry.unregister(claim.runId());
            Thread.interrupted();
            log.debug(
                    "Execution wait interrupted for run {} attempt {}; leaving recovery to the lease reaper",
                    claim.runId(),
                    claim.attemptNo());
        } catch (ExecutionException exception) {
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding failure for lost claim on run {}", claim.runId());
                return;
            }
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            finishFailure(
                    claim,
                    active,
                    AttemptStatus.FAILED,
                    isRetryable(cause),
                    describe(cause),
                    logger,
                    timeSource.now());
        } catch (RuntimeException exception) {
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding failure for lost claim on run {}", claim.runId());
                return;
            }
            finishFailure(
                    claim,
                    active,
                    AttemptStatus.FAILED,
                    isRetryable(exception),
                    describe(exception),
                    logger,
                    timeSource.now());
        }
    }

    private void completeSuccess(
            ClaimedRun claim,
            ActiveClaim active,
            JobExecutionResult result,
            BufferedJobLogger logger) {
        String summary = redactAndTruncate(result.summary(), MAX_SUMMARY_BYTES);
        if (summary == null || summary.isBlank()) {
            summary = "Completed";
        }
        String output = result.output();
        output = output == null ? null : secretRedactor.redactText(output);
        if (Utf8Text.exceeds(output, MAX_OUTPUT_BYTES)) {
            finishFailure(
                    claim,
                    active,
                    AttemptStatus.FAILED,
                    false,
                    "result output exceeds 1 MiB limit",
                    logger,
                    timeSource.now());
            return;
        }
        Instant finishedAt = timeSource.now();
        long durationMillis = elapsedMillis(active.startedAt(), finishedAt);
        logger.info("Completed in " + durationMillis + " ms: " + summary);
        flushLogs(claim, logger);
        boolean completed =
                runCompletion.completeSuccess(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        output,
                        summary,
                        finishedAt);
        if (!completed) {
            log.debug(
                    "Fenced completion rejected for run {} attempt {}",
                    claim.runId(),
                    claim.attemptNo());
        }
    }

    private void finishFailure(
            ClaimedRun claim,
            ActiveClaim active,
            AttemptStatus attemptStatus,
            boolean retryable,
            String rawError,
            BufferedJobLogger logger,
            Instant finishedAt) {
        if (active.isClaimLost()) {
            log.debug("Discarding failure for lost claim on run {}", claim.runId());
            return;
        }
        long durationMillis = elapsedMillis(active.startedAt(), finishedAt);
        String error = redactAndTruncate(rawError, MAX_ERROR_BYTES);
        String label = attemptStatus == AttemptStatus.TIMED_OUT ? "Timed out in " : "Failed in ";
        logger.error(label + durationMillis + " ms: " + error);
        flushLogs(claim, logger);
        RetryDecision decision =
                RetryPolicy.decide(
                        retryable,
                        claim.attemptNo(),
                        claim.maxAttempts(),
                        claim.job().getRetryBackoffSeconds(),
                        maxBackoffSeconds,
                        finishedAt);
        boolean completed =
                runCompletion.completeFailure(
                        claim.runId(),
                        claim.attemptId(),
                        claim.claimToken(),
                        attemptStatus,
                        decision,
                        error,
                        finishedAt);
        if (!completed) {
            log.debug(
                    "Fenced failure rejected for run {} attempt {}",
                    claim.runId(),
                    claim.attemptNo());
        }
    }

    private void flushLogs(ClaimedRun claim, BufferedJobLogger logger) {
        for (BufferedJobLogger.Entry entry : logger.snapshot()) {
            String message = redactAndTruncate(entry.message(), MAX_LOG_MESSAGE_BYTES);
            int inserted =
                    runLogRepository.insertFenced(
                            claim.runId(),
                            claim.attemptId(),
                            claim.claimToken(),
                            entry.timestamp(),
                            entry.level().name(),
                            message);
            if (inserted == 0) {
                log.debug(
                        "Discarding stale log line for run {} attempt {}",
                        claim.runId(),
                        claim.attemptNo());
                return;
            }
        }
    }

    private String redactAndTruncate(String text, int maxBytes) {
        String redacted = secretRedactor.redactText(text);
        return Utf8Text.truncate(redacted, maxBytes);
    }

    private static long elapsedMillis(Instant startedAt, Instant finishedAt) {
        return Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
    }

    private static boolean isRetryable(Throwable exception) {
        if (exception instanceof JobExecutionException jobExecutionException) {
            return jobExecutionException.isRetryable();
        }
        if (exception instanceof IllegalStateException) {
            return false;
        }
        return true;
    }

    private static String describe(Throwable exception) {
        if (exception instanceof JobExecutionException) {
            String message = exception.getMessage();
            return message == null || message.isBlank()
                    ? "Job execution failed"
                    : message;
        }
        String message = exception.getMessage();
        String type = exception.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }
}
