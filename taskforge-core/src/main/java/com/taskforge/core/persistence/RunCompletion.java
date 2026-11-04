package com.taskforge.core.persistence;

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
                    finished_at = :now,
                    next_attempt_at = NULL,
                    result_output = :resultOutput,
                    result_summary = :resultSummary,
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
                "SUCCEEDED",
                "SUCCEEDED",
                null,
                output,
                summary,
                now);
    }

    @Transactional
    public boolean completeFailure(
            UUID runId, long attemptId, UUID claimToken, String errorMessage, Instant now) {
        return complete(
                runId,
                attemptId,
                claimToken,
                "DEAD",
                "FAILED",
                errorMessage,
                null,
                null,
                now);
    }

    private boolean complete(
            UUID runId,
            long attemptId,
            UUID claimToken,
            String nextState,
            String attemptStatus,
            String errorMessage,
            String output,
            String summary,
            Instant now) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(claimToken, "claimToken must not be null");
        Objects.requireNonNull(now, "now must not be null");
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("attemptId", attemptId)
                        .addValue("claimToken", claimToken)
                        .addValue("nextState", nextState)
                        .addValue("attemptStatus", attemptStatus)
                        .addValue("errorMessage", errorMessage, Types.VARCHAR)
                        .addValue("resultOutput", output, Types.VARCHAR)
                        .addValue("resultSummary", summary, Types.VARCHAR)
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
