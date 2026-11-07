package com.taskforge.core.persistence;

import com.taskforge.core.execution.RetryDecision;
import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.model.RunState;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

public class RunCompletion {

    private static final String COMPLETE_SQL =
            """
            WITH target AS (
                SELECT r.id AS run_id, a.id AS attempt_id
                FROM job_run r
                JOIN job_run_attempt a
                  ON a.run_id = r.id
                 AND a.id = :attemptId
                WHERE r.id = :runId
                  AND r.claim_token = :claimToken
                  AND r.state = 'RUNNING'
                  AND a.claim_token = :claimToken
                  AND a.status = 'RUNNING'
                FOR UPDATE OF r, a
            ),
            finished_run AS (
                UPDATE job_run r
                SET state = :nextState,
                    claimed_by = NULL,
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    finished_at = CASE
                        WHEN :nextState IN ('SUCCEEDED', 'DEAD') THEN :now
                        ELSE NULL
                    END,
                    next_attempt_at = CASE
                        WHEN :nextState = 'RETRY_WAIT'
                            THEN CAST(:nextAttemptAt AS timestamptz)
                        ELSE NULL
                    END,
                    result_output = CASE
                        WHEN :nextState = 'SUCCEEDED' THEN :resultOutput
                        ELSE NULL
                    END,
                    result_summary = CASE
                        WHEN :nextState = 'SUCCEEDED' THEN :resultSummary
                        ELSE NULL
                    END,
                    error_message = :errorMessage,
                    updated_at = :now
                FROM target t
                WHERE r.id = t.run_id
                RETURNING r.id
            ),
            finished_attempt AS (
                UPDATE job_run_attempt a
                SET status = :attemptStatus,
                    finished_at = :now,
                    error_message = :errorMessage
                FROM target t
                WHERE a.id = t.attempt_id
                RETURNING a.id
            )
            SELECT (SELECT COUNT(*) FROM finished_run) AS run_rows,
                   (SELECT COUNT(*) FROM finished_attempt) AS attempt_rows
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public RunCompletion(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    @Transactional
    public boolean completeSuccess(
            UUID runId,
            long attemptId,
            UUID claimToken,
            String output,
            String summary,
            Instant now) {
        return complete(
                runId,
                attemptId,
                claimToken,
                RunState.SUCCEEDED,
                null,
                AttemptStatus.SUCCEEDED,
                null,
                output,
                summary,
                now);
    }

    @Transactional
    public boolean completeFailure(
            UUID runId,
            long attemptId,
            UUID claimToken,
            AttemptStatus attemptStatus,
            RetryDecision decision,
            String errorMessage,
            Instant now) {
        Objects.requireNonNull(decision, "decision must not be null");
        if (attemptStatus != AttemptStatus.FAILED && attemptStatus != AttemptStatus.TIMED_OUT) {
            throw new IllegalArgumentException(
                    "attemptStatus must be FAILED or TIMED_OUT for a failed completion");
        }
        return complete(
                runId,
                attemptId,
                claimToken,
                decision.nextState(),
                decision.nextAttemptAt(),
                attemptStatus,
                errorMessage,
                null,
                null,
                now);
    }

    private boolean complete(
            UUID runId,
            long attemptId,
            UUID claimToken,
            RunState nextState,
            Instant nextAttemptAt,
            AttemptStatus attemptStatus,
            String errorMessage,
            String output,
            String summary,
            Instant now) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(claimToken, "claimToken must not be null");
        Objects.requireNonNull(nextState, "nextState must not be null");
        Objects.requireNonNull(attemptStatus, "attemptStatus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if ((nextState == RunState.RETRY_WAIT) != (nextAttemptAt != null)) {
            throw new IllegalArgumentException(
                    "nextAttemptAt must be set exactly when nextState is RETRY_WAIT");
        }
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("attemptId", attemptId)
                        .addValue("claimToken", claimToken)
                        .addValue("nextState", nextState.name())
                        .addValue("attemptStatus", attemptStatus.name())
                        .addValue("errorMessage", errorMessage, Types.VARCHAR)
                        .addValue("resultOutput", output, Types.VARCHAR)
                        .addValue("resultSummary", summary, Types.VARCHAR)
                        .addValue(
                                "nextAttemptAt",
                                nextAttemptAt == null
                                        ? null
                                        : OffsetDateTime.ofInstant(nextAttemptAt, ZoneOffset.UTC),
                                Types.TIMESTAMP_WITH_TIMEZONE)
                        .addValue("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        COMPLETE_SQL,
                        parameters,
                        (resultSet, rowNumber) ->
                                resultSet.getInt("run_rows") == 1
                                        && resultSet.getInt("attempt_rows") == 1));
    }
}
