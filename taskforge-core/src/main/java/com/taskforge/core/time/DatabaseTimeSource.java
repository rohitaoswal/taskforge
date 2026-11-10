package com.taskforge.core.time;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public final class DatabaseTimeSource implements TimeSource {

    private final NamedParameterJdbcTemplate jdbc;

    public DatabaseTimeSource(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
    }

    @Override
    public Instant now() {
        return jdbc.queryForObject(
                "SELECT clock_timestamp()",
                Map.of(),
                (resultSet, rowNumber) ->
                        resultSet.getObject(1, OffsetDateTime.class).toInstant());
    }
}
