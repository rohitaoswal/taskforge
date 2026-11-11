package com.taskforge.api.config;

import com.taskforge.core.persistence.WorkerDirectory;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration
@EntityScan(basePackages = "com.taskforge.core.model")
@EnableJpaRepositories(basePackages = "com.taskforge.core.repository")
public class PersistenceConfig {

    @Bean
    public WorkerDirectory workerDirectory(NamedParameterJdbcTemplate jdbc) {
        return new WorkerDirectory(jdbc);
    }
}
