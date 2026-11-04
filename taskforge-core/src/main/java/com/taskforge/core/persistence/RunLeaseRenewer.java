package com.taskforge.core.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

public class RunLeaseRenewer {

    private static final String RENEW_SQL =
            """
            WITH target AS (
                SELECT r.id AS run_id, a.id AS attempt_id
                FROM job_run r
                JOIN job_run_attempt a
                  ON a.run_id = r.id
                 AND a.id = :attemptId
                 AND a.worker_id = :workerId
                 AND a.claim_token = :claimToken
                 AND a.status = 'RUNNING'
                WHERE r.id = :runId
                  AND r.claimed_by = :workerId
                  AND r.claim_token = :claimToken
                  AND r.state = 'RUNNING'
                FOR UPDATE OF r, a
            ),
            renewed_run AS (
                UPDATE job_run r
                SET lease_expires_at = :leaseExpiresAt,
                    updated_at = :now
                FROM target t
                WHERE r.id = t.run_id
                RETURNING r.id
            ),
            renewed_attempt AS (
                UPDATE job_run_attempt a
                SET heartbeat_at = :now,
                    lease_expires_at = :leaseExpiresAt
                FROM target t
                WHERE a.id = t.attempt_id
                RETURNING a.id
            )
            SELECT (SELECT COUNT(*) FROM renewed_run) AS run_rows,
                   (SELECT COUNT(*) FROM renewed_attempt) AS attempt_rows
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public RunLeaseRenewer(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    @Transactional
    public boolean renew(
            UUID runId,
            long attemptId,
            UUID workerId,
            UUID claimToken,
            Duration lease,
            Instant now) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(claimToken, "claimToken must not be null");
        Objects.requireNonNull(lease, "lease must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("attemptId", attemptId)
                        .addValue("workerId", workerId)
                        .addValue("claimToken", claimToken)
                        .addValue("leaseExpiresAt", time(now.plus(lease)))
                        .addValue("now", time(now));
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        RENEW_SQL,
                        parameters,
                        (resultSet, rowNumber) ->
                                resultSet.getInt("run_rows") == 1
                                        && resultSet.getInt("attempt_rows") == 1));
    }

    private static OffsetDateTime time(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
