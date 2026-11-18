package com.taskforge.core.persistence;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public final class WorkerDirectory {

    private static final String FROM_AND_SELECT =
            """
            SELECT w.worker_id,
                   w.hostname,
                   w.pid,
                   w.version,
                   w.started_at,
                   w.last_heartbeat_at,
                   w.stopped_at,
                   (SELECT COUNT(*)
                    FROM job_run r
                    WHERE r.claimed_by = w.worker_id
                      AND r.state = 'RUNNING') AS current_run_count
            FROM (
                SELECT worker_id, hostname, pid, version, started_at,
                       last_heartbeat_at, stopped_at
                FROM worker
                ORDER BY last_heartbeat_at DESC, worker_id ASC
                LIMIT :limit OFFSET :offset
            ) w
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public WorkerDirectory(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    public Page<WorkerSummary> list(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable must not be null");
        long total =
                Objects.requireNonNullElse(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM worker", new MapSqlParameterSource(), Long.class),
                        0L);
        List<WorkerSummary> content =
                jdbc.query(
                        FROM_AND_SELECT
                                + """
                                ORDER BY w.last_heartbeat_at DESC, w.worker_id ASC
                                """,
                        new MapSqlParameterSource()
                                .addValue("limit", pageable.getPageSize())
                                .addValue("offset", pageable.getOffset()),
                        (resultSet, rowNumber) ->
                                new WorkerSummary(
                                        resultSet.getObject("worker_id", UUID.class),
                                        resultSet.getString("hostname"),
                                        resultSet.getInt("pid"),
                                        resultSet.getString("version"),
                                        instant(resultSet.getObject("started_at", OffsetDateTime.class)),
                                        instant(resultSet.getObject("last_heartbeat_at", OffsetDateTime.class)),
                                        instant(resultSet.getObject("stopped_at", OffsetDateTime.class)),
                                        resultSet.getInt("current_run_count")));
        return new PageImpl<>(content, pageable, total);
    }

    private static java.time.Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
