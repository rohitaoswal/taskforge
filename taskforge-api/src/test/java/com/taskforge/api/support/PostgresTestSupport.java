package com.taskforge.api.support;

import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

public abstract class PostgresTestSupport {

    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:17-alpine");
    private static final String TEST_JWT_SECRET =
            UUID.randomUUID().toString() + UUID.randomUUID();

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "3");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "0");
        registry.add("taskforge.security.jwt.secret", () -> TEST_JWT_SECRET);
        registry.add("taskforge.security.jwt.expiry-seconds", () -> "3600");
        registry.add(
                "taskforge.http.allowed-hosts",
                () -> "api.example.com,.allowed.example.com,example.com");
        registry.add("taskforge.scheduler.tick-enabled", () -> "false");
    }
}
