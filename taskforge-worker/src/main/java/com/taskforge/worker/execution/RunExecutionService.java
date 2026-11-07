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
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.handler.JobHandlerRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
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
    private final Clock clock;
    private final int maxBackoffSeconds;

    public RunExecutionService(
            JobHandlerRegistry handlerRegistry,
            RunCompletion runCompletion,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor,
            ClaimRegistry claimRegistry,
            Clock clock,
            int maxBackoffSeconds) {
        this.handlerRegistry =
                Objects.requireNonNull(handlerRegistry, "handlerRegistry must not be null");
        this.runCompletion = Objects.requireNonNull(runCompletion, "runCompletion must not be null");
        this.runLogRepository =
                Objects.requireNonNull(runLogRepository, "runLogRepository must not be null");
        this.secretRedactor = Objects.requireNonNull(secretRedactor, "secretRedactor must not be null");
        this.claimRegistry =
                Objects.requireNonNull(claimRegistry, "claimRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.maxBackoffSeconds = maxBackoffSeconds;
    }

    public void execute(ClaimedRun claim, ActiveClaim active) {
        Objects.requireNonNull(claim, "claim must not be null");
        Objects.requireNonNull(active, "active must not be null");
        BufferedJobLogger logger = new BufferedJobLogger(clock);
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
        try {
            JobHandler handler = handlerRegistry.handlerFor(job.getJobType());
            JobExecutionResult result = handler.execute(context);
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding result for lost claim on run {}", claim.runId());
                return;
            }
            String summary = redactAndTruncate(result.summary(), MAX_SUMMARY_BYTES);
            if (summary == null || summary.isBlank()) {
                summary = "Completed";
            }
            String output = result.output();
            output = output == null ? null : secretRedactor.redactText(output);
            if (Utf8Text.exceeds(output, MAX_OUTPUT_BYTES)) {
                throw JobExecutionException.nonRetryable("result output exceeds 1 MiB limit");
            }
            Instant finishedAt = clock.instant();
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
        } catch (Exception exception) {
            claimRegistry.unregister(claim.runId());
            if (active.isClaimLost()) {
                log.debug("Discarding failure for lost claim on run {}", claim.runId());
                return;
            }
            Instant finishedAt = clock.instant();
            long durationMillis = elapsedMillis(active.startedAt(), finishedAt);
            String error = redactAndTruncate(describe(exception), MAX_ERROR_BYTES);
            logger.error("Failed in " + durationMillis + " ms: " + error);
            flushLogs(claim, logger);
            RetryDecision decision =
                    RetryPolicy.decide(
                            isRetryable(exception),
                            claim.attemptNo(),
                            claim.maxAttempts(),
                            job.getRetryBackoffSeconds(),
                            maxBackoffSeconds,
                            finishedAt);
            boolean completed =
                    runCompletion.completeFailure(
                            claim.runId(),
                            claim.attemptId(),
                            claim.claimToken(),
                            AttemptStatus.FAILED,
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
