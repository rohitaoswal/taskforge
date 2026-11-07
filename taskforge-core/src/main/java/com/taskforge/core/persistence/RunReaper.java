package com.taskforge.core.persistence;

import com.taskforge.core.execution.RetryDecision;
import com.taskforge.core.execution.RetryPolicy;
import com.taskforge.core.model.RunState;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

public class RunReaper {

    private static final String EXPIRED_SQL =
            """
            WITH expired AS (
                SELECT r.id AS run_id, r.attempt_count, r.max_attempts,
                       r.claim_token AS expired_claim_token, a.id AS attempt_id,
                       j.retry_backoff_seconds
                FROM job_run r
                JOIN job_run_attempt a
                  ON a.run_id = r.id
                 AND a.attempt_no = r.attempt_count
                 AND a.claim_token = r.claim_token
                 AND a.status = 'RUNNING'
                JOIN job j ON j.id = r.job_id
                WHERE r.state = 'RUNNING'
                  AND r.lease_expires_at IS NOT NULL
                  AND r.lease_expires_at < :now
                ORDER BY r.lease_expires_at, r.id
                LIMIT :batchSize
                FOR UPDATE OF r, a SKIP LOCKED
            )
            SELECT run_id, attempt_id, attempt_count, max_attempts,
                   expired_claim_token, retry_backoff_seconds
            FROM expired
            """;

    private static final String EXPIRE_ATTEMPT_SQL =
            """
            UPDATE job_run_attempt
            SET status = 'LEASE_EXPIRED',
                finished_at = :now,
                error_message = COALESCE(error_message, 'lease expired')
            WHERE id = :attemptId
              AND run_id = :runId
              AND attempt_no = :attemptCount
              AND claim_token = :expiredClaimToken
              AND status = 'RUNNING'
            """;

    private static final String EXPIRE_RUN_RETRY_SQL =
            """
            UPDATE job_run
            SET state = 'RETRY_WAIT',
                next_attempt_at = :nextAttemptAt,
                claimed_by = NULL,
                claim_token = NULL,
                lease_expires_at = NULL,
                finished_at = NULL,
                error_message = COALESCE(error_message, 'lease expired: worker stopped heartbeating'),
                updated_at = :now
            WHERE id = :runId
              AND claim_token = :expiredClaimToken
              AND state = 'RUNNING'
            """;
    private static final String EXPIRE_RUN_DEAD_SQL =
            """
            UPDATE job_run
            SET state = 'DEAD',
                next_attempt_at = NULL,
                claimed_by = NULL,
                claim_token = NULL,
                lease_expires_at = NULL,
                finished_at = :now,
                error_message = COALESCE(error_message, 'lease expired: worker stopped heartbeating'),
                updated_at = :now
            WHERE id = :runId
              AND claim_token = :expiredClaimToken
              AND state = 'RUNNING'
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public RunReaper(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    @Transactional
    public int recoverExpired(Instant now, int batchSize, int maxBackoffSeconds) {
        Objects.requireNonNull(now, "now must not be null");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1");
        }
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("now", time(now))
                        .addValue("batchSize", batchSize);
        List<ExpiredRow> expired =
                jdbc.query(
                        EXPIRED_SQL,
                        parameters,
                        (resultSet, rowNumber) ->
                                new ExpiredRow(
                                        resultSet.getObject("run_id", UUID.class),
                                        resultSet.getLong("attempt_id"),
                                        resultSet.getInt("attempt_count"),
                                        resultSet.getInt("max_attempts"),
                                        resultSet.getObject("expired_claim_token", UUID.class),
                                        resultSet.getInt("retry_backoff_seconds")));
        int recovered = 0;
        for (ExpiredRow row : expired) {
            MapSqlParameterSource rowParameters =
                    new MapSqlParameterSource()
                            .addValue("runId", row.runId())
                            .addValue("attemptId", row.attemptId())
                            .addValue("attemptCount", row.attemptCount())
                            .addValue("expiredClaimToken", row.expiredClaimToken())
                            .addValue("now", time(now));
            int attemptRows = jdbc.update(EXPIRE_ATTEMPT_SQL, rowParameters);
            RetryDecision decision =
                    RetryPolicy.decide(
                            true,
                            row.attemptCount(),
                            row.maxAttempts(),
                            row.retryBackoffSeconds(),
                            maxBackoffSeconds,
                            now);
            int runRows;
            if (decision.nextState() == RunState.DEAD) {
                runRows = jdbc.update(EXPIRE_RUN_DEAD_SQL, rowParameters);
            } else {
                rowParameters.addValue(
                        "nextAttemptAt",
                        time(decision.nextAttemptAt()),
                        Types.TIMESTAMP_WITH_TIMEZONE);
                runRows = jdbc.update(EXPIRE_RUN_RETRY_SQL, rowParameters);
            }
            if (attemptRows != 1 || runRows != 1) {
                throw new IllegalStateException(
                        "Lease recovery lost its fence for run " + row.runId());
            }
            recovered++;
        }
        return recovered;
    }

    private static OffsetDateTime time(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private record ExpiredRow(
            UUID runId,
            long attemptId,
            int attemptCount,
            int maxAttempts,
            UUID expiredClaimToken,
            int retryBackoffSeconds) {
    }
}
