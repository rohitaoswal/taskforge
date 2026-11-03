package com.taskforge.worker.config;

import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.worker.WorkerRuntime;
import com.taskforge.worker.heartbeat.HeartbeatService;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration
@EnableConfigurationProperties(WorkerProperties.class)
public class WorkerConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public WorkerIdentity workerIdentity(WorkerProperties properties) {
        return WorkerIdentity.current(properties.version());
    }

    @Bean
    public WorkerRegistry workerRegistry(NamedParameterJdbcTemplate jdbc) {
        return new WorkerRegistry(jdbc);
    }

    @Bean
    public HeartbeatService heartbeatService(
            WorkerRegistry workerRegistry,
            WorkerIdentity identity,
            WorkerProperties properties,
            Clock clock) {
        return new HeartbeatService(workerRegistry, identity, properties, clock);
    }

    @Bean
    public WorkerRuntime workerRuntime(
            WorkerProperties properties,
            WorkerIdentity identity,
            WorkerRegistry workerRegistry,
            HeartbeatService heartbeatService,
            Clock clock) {
        return new WorkerRuntime(
                properties, identity, workerRegistry, heartbeatService, clock);
    }
}
