package com.taskforge.core.persistence;

import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.model.Job;
import com.taskforge.core.repository.JobRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

public class RunClaimer {

    private static final String CLAIM_SQL =
            """
            WITH due AS (
                SELECT r.id
                FROM job_run r
                JOIN job j ON j.id = r.job_id
                WHERE (
                    (r.state = 'PENDING' AND r.next_attempt_at <= :now)
                    OR (r.state = 'RETRY_WAIT' AND r.next_attempt_at <= :now)
                )
                  AND j.deleted_at IS NULL
                ORDER BY r.next_attempt_at, r.id
                LIMIT :batchSize
                FOR UPDATE OF r, j SKIP LOCKED
            ),
            claimed AS (
                UPDATE job_run r
                SET state = 'RUNNING',
                    attempt_count = r.attempt_count + 1,
                    claimed_by = :workerId,
                    claim_token = gen_random_uuid(),
                    lease_expires_at = :leaseExpiresAt,
                    started_at = COALESCE(r.started_at, :now),
                    next_attempt_at = NULL,
                    updated_at = :now
                FROM due
                WHERE r.id = due.id
                RETURNING r.id, r.job_id, r.attempt_count, r.claimed_by,
                          r.claim_token, r.lease_expires_at, r.max_attempts
            ),
            attempts AS (
                INSERT INTO job_run_attempt
                    (run_id, attempt_no, worker_id, claim_token, status,
                     started_at, heartbeat_at, lease_expires_at)
                SELECT id, attempt_count, claimed_by, claim_token, 'RUNNING',
                       :now, :now, lease_expires_at
                FROM claimed
                RETURNING id, run_id, attempt_no, worker_id, claim_token, lease_expires_at
            )
            SELECT c.id AS run_id, c.job_id, a.attempt_no, a.worker_id,
                   a.claim_token, a.id AS attempt_id, a.lease_expires_at, c.max_attempts
            FROM claimed c
            JOIN attempts a ON a.run_id = c.id AND a.attempt_no = c.attempt_count
            ORDER BY c.id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final JobRepository jobRepository;

    public RunClaimer(NamedParameterJdbcTemplate jdbc, JobRepository jobRepository) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.jobRepository = Objects.requireNonNull(jobRepository, "jobRepository must not be null");
    }

    @Transactional
    public List<ClaimedRun> claim(UUID workerId, int batchSize, Duration lease, Instant now) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(lease, "lease must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1");
        }
        if (lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        Instant leaseExpiresAt = now.plus(lease);
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("workerId", workerId)
                        .addValue("now", time(now))
                        .addValue("leaseExpiresAt", time(leaseExpiresAt))
                        .addValue("batchSize", batchSize);
        List<ClaimRow> rows =
                jdbc.query(
                        CLAIM_SQL,
                        parameters,
                        (resultSet, rowNumber) ->
                                new ClaimRow(
                                        resultSet.getObject("run_id", UUID.class),
                                        resultSet.getObject("job_id", UUID.class),
                                        resultSet.getLong("attempt_id"),
                                        resultSet.getInt("attempt_no"),
                                        resultSet.getInt("max_attempts"),
                                        resultSet.getObject("claim_token", UUID.class),
                                        resultSet
                                                .getObject("lease_expires_at", OffsetDateTime.class)
                                                .toInstant()));
        if (rows.isEmpty()) {
            return List.of();
        }
        List<ClaimedRun> claimed = new ArrayList<>(rows.size());
        for (ClaimRow row : rows) {
            Job job =
                    jobRepository
                            .findById(row.jobId())
                            .orElseThrow(
                                    () ->
                                            new IllegalStateException(
                                                    "Claimed job " + row.jobId() + " no longer exists"));
            claimed.add(
                    new ClaimedRun(
                            row.runId(),
                            row.jobId(),
                            row.attemptId(),
                            row.attemptNo(),
                            row.maxAttempts(),
                            workerId,
                            row.claimToken(),
                            row.leaseExpiresAt(),
                            job));
        }
        return List.copyOf(claimed);
    }

    private static OffsetDateTime time(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private record ClaimRow(
            UUID runId,
            UUID jobId,
            long attemptId,
            int attemptNo,
            int maxAttempts,
            UUID claimToken,
            Instant leaseExpiresAt) {
    }
}
