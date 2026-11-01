package com.taskforge.api.health;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class HealthService {

    private static final Logger log = LoggerFactory.getLogger(HealthService.class);
    private static final int VALIDATION_TIMEOUT_SECONDS = 2;

    private final DataSource dataSource;

    public HealthService(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public HealthResponse check() {
        try (Connection connection = dataSource.getConnection()) {
            if (connection.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                return HealthResponse.up(Instant.now());
            }
            log.warn("Database health check reports an invalid connection");
            return HealthResponse.down(Instant.now());
        } catch (SQLException exception) {
            log.warn("Database health check failed: {}", exception.getMessage());
            return HealthResponse.down(Instant.now());
        }
    }
}
