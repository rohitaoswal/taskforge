package com.taskforge.worker.support;

import java.nio.file.Path;
import java.nio.file.Paths;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

public abstract class PostgresTestSupport {

    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:17-alpine");
    private static final Path MIGRATIONS =
            Paths.get(
                            System.getProperty("user.dir"),
                            "..",
                            "taskforge-api",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration")
                    .toAbsolutePath()
                    .normalize();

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
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add(
                "spring.flyway.locations",
                () -> "filesystem:" + MIGRATIONS.toString().replace('\\', '/'));
        registry.add("taskforge.worker.enabled", () -> "false");
    }
}
