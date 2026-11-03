package com.taskforge.core.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public class WorkerRegistry {

    private final NamedParameterJdbcTemplate jdbc;

    public WorkerRegistry(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    public void register(
            UUID workerId, String hostname, int pid, String version, Instant now) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(hostname, "hostname must not be null");
        Objects.requireNonNull(version, "version must not be null");
        Objects.requireNonNull(now, "now must not be null");
        jdbc.update(
                """
                INSERT INTO worker (
                    worker_id, hostname, pid, version, started_at, last_heartbeat_at, stopped_at
                ) VALUES (
                    :workerId, :hostname, :pid, :version, :now, :now, NULL
                )
                ON CONFLICT (worker_id) DO UPDATE
                SET last_heartbeat_at = EXCLUDED.last_heartbeat_at,
                    stopped_at = NULL
                """,
                new MapSqlParameterSource()
                        .addValue("workerId", workerId)
                        .addValue("hostname", hostname)
                        .addValue("pid", pid)
                        .addValue("version", version)
                        .addValue("now", time(now)));
    }

    public int touchHeartbeat(UUID workerId, Instant now) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return jdbc.update(
                """
                UPDATE worker
                SET last_heartbeat_at = :now
                WHERE worker_id = :workerId
                  AND stopped_at IS NULL
                """,
                new MapSqlParameterSource()
                        .addValue("workerId", workerId)
                        .addValue("now", time(now)));
    }

    public int markStopped(UUID workerId, Instant now) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return jdbc.update(
                """
                UPDATE worker
                SET stopped_at = :now
                WHERE worker_id = :workerId
                  AND stopped_at IS NULL
                """,
                new MapSqlParameterSource()
                        .addValue("workerId", workerId)
                        .addValue("now", time(now)));
    }

    public int markStaleWorkers(Instant staleBefore, Instant now) {
        Objects.requireNonNull(staleBefore, "staleBefore must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return jdbc.update(
                """
                UPDATE worker
                SET stopped_at = :now
                WHERE stopped_at IS NULL
                  AND last_heartbeat_at < :staleBefore
                """,
                new MapSqlParameterSource()
                        .addValue("staleBefore", time(staleBefore))
                        .addValue("now", time(now)));
    }

    private static OffsetDateTime time(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
