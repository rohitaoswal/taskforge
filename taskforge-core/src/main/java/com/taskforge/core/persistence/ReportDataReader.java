package com.taskforge.core.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public final class ReportDataReader {

    public static final Set<String> REPORT_NAMES =
            Set.of("jobs-summary", "runs-summary", "workers-summary");

    private static final int MAX_ROWS = 2000;

    private static final String JOBS_REPORT =
            """
            SELECT id::text AS job_id, name, job_type, schedule_kind, enabled,
                   deleted_at IS NOT NULL AS deleted, max_attempts,
                   retry_backoff_seconds, timeout_seconds, next_run_at,
                   created_at, updated_at
            FROM job
            WHERE created_at <= :snapshotAt
            ORDER BY created_at, id
            LIMIT :maxRows
            """;

    private static final String RUNS_REPORT =
            """
            SELECT id::text AS run_id, job_id::text AS job_id, trigger_kind, state,
                   attempt_count, max_attempts, scheduled_for, started_at,
                   finished_at, created_at
            FROM job_run
            WHERE created_at <= :snapshotAt
              AND id <> :triggerRunId
            ORDER BY created_at, id
            LIMIT :maxRows
            """;

    private static final String WORKERS_REPORT =
            """
            SELECT worker_id::text AS worker_id, hostname, pid, version, started_at,
                   CASE WHEN last_heartbeat_at > :snapshotAt
                        THEN :snapshotAt ELSE last_heartbeat_at END AS last_heartbeat_at,
                   CASE WHEN stopped_at > :snapshotAt
                        THEN NULL ELSE stopped_at END AS stopped_at
            FROM worker
            WHERE started_at <= :snapshotAt
            ORDER BY started_at, worker_id
            LIMIT :maxRows
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public ReportDataReader(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    public String buildCsv(String reportName, UUID triggerRunId) {
        Objects.requireNonNull(triggerRunId, "triggerRunId must not be null");
        Instant snapshotAt = snapshotTime(triggerRunId);
        MapSqlParameterSource parameters =
                new MapSqlParameterSource()
                        .addValue("snapshotAt", OffsetDateTime.ofInstant(snapshotAt, java.time.ZoneOffset.UTC))
                        .addValue("triggerRunId", triggerRunId)
                        .addValue("maxRows", MAX_ROWS);
        return switch (reportName == null ? "" : reportName) {
            case "jobs-summary" ->
                    build(
                            List.of(
                                    "job_id",
                                    "name",
                                    "job_type",
                                    "schedule_kind",
                                    "enabled",
                                    "deleted",
                                    "max_attempts",
                                    "retry_backoff_seconds",
                                    "timeout_seconds",
                                    "next_run_at",
                                    "created_at",
                                    "updated_at"),
                            jdbc.query(JOBS_REPORT, parameters, ReportDataReader::jobsRow));
            case "runs-summary" ->
                    build(
                            List.of(
                                    "run_id",
                                    "job_id",
                                    "trigger_kind",
                                    "state",
                                    "attempt_count",
                                    "max_attempts",
                                    "scheduled_for",
                                    "started_at",
                                    "finished_at",
                                    "created_at"),
                            jdbc.query(RUNS_REPORT, parameters, ReportDataReader::runsRow));
            case "workers-summary" ->
                    build(
                            List.of(
                                    "worker_id",
                                    "hostname",
                                    "pid",
                                    "version",
                                    "started_at",
                                    "last_heartbeat_at",
                                    "stopped_at"),
                            jdbc.query(WORKERS_REPORT, parameters, ReportDataReader::workersRow));
            default -> throw new IllegalArgumentException("Unknown report definition");
        };
    }

    private Instant snapshotTime(UUID triggerRunId) {
        OffsetDateTime created =
                jdbc.queryForObject(
                        "SELECT created_at FROM job_run WHERE id = :runId",
                        Map.of("runId", triggerRunId),
                        (resultSet, rowNumber) ->
                                resultSet.getObject(1, OffsetDateTime.class));
        if (created == null) {
            throw new IllegalStateException("Trigger run was not found");
        }
        return created.toInstant();
    }

    private static List<String> jobsRow(ResultSet resultSet, int rowNumber) throws SQLException {
        return List.of(
                text(resultSet, "job_id"),
                text(resultSet, "name"),
                text(resultSet, "job_type"),
                text(resultSet, "schedule_kind"),
                text(resultSet, "enabled"),
                text(resultSet, "deleted"),
                text(resultSet, "max_attempts"),
                text(resultSet, "retry_backoff_seconds"),
                text(resultSet, "timeout_seconds"),
                timestamp(resultSet, "next_run_at"),
                timestamp(resultSet, "created_at"),
                timestamp(resultSet, "updated_at"));
    }

    private static List<String> runsRow(ResultSet resultSet, int rowNumber) throws SQLException {
        return List.of(
                text(resultSet, "run_id"),
                text(resultSet, "job_id"),
                text(resultSet, "trigger_kind"),
                text(resultSet, "state"),
                text(resultSet, "attempt_count"),
                text(resultSet, "max_attempts"),
                timestamp(resultSet, "scheduled_for"),
                timestamp(resultSet, "started_at"),
                timestamp(resultSet, "finished_at"),
                timestamp(resultSet, "created_at"));
    }

    private static List<String> workersRow(ResultSet resultSet, int rowNumber) throws SQLException {
        return List.of(
                text(resultSet, "worker_id"),
                text(resultSet, "hostname"),
                text(resultSet, "pid"),
                text(resultSet, "version"),
                timestamp(resultSet, "started_at"),
                timestamp(resultSet, "last_heartbeat_at"),
                timestamp(resultSet, "stopped_at"));
    }

    private static String build(List<String> header, List<List<String>> rows) {
        StringBuilder csv = new StringBuilder();
        appendRow(csv, header);
        for (List<String> row : rows) {
            appendRow(csv, row);
        }
        return csv.toString();
    }

    static String encodeRow(List<String> fields) {
        StringBuilder csv = new StringBuilder();
        appendRow(csv, fields);
        return csv.toString();
    }

    private static void appendRow(StringBuilder csv, List<String> fields) {
        for (int index = 0; index < fields.size(); index++) {
            if (index > 0) {
                csv.append(',');
            }
            csv.append(escape(fields.get(index)));
        }
        csv.append('\n');
    }

    static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String neutralised = value;
        char first = value.charAt(0);
        if (first == '='
                || first == '+'
                || first == '-'
                || first == '@'
                || first == '\t'
                || first == '\r') {
            neutralised = "'" + value;
        }
        if (neutralised.indexOf(',') < 0
                && neutralised.indexOf('"') < 0
                && neutralised.indexOf('\n') < 0
                && neutralised.indexOf('\r') < 0) {
            return neutralised;
        }
        return '"' + neutralised.replace("\"", "\"\"") + '"';
    }

    private static String text(ResultSet resultSet, String column) throws SQLException {
        Object value = resultSet.getObject(column);
        return value == null ? "" : value.toString();
    }

    private static String timestamp(ResultSet resultSet, String column) throws SQLException {
        OffsetDateTime value = resultSet.getObject(column, OffsetDateTime.class);
        return value == null ? "" : value.toInstant().toString();
    }
}
