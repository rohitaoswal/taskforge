package com.taskforge.worker.config;

import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.worker.WorkerRuntime;
import com.taskforge.worker.execution.ClaimRegistry;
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
    public RunClaimer runClaimer(
            NamedParameterJdbcTemplate jdbc, JobRepository jobRepository) {
        return new RunClaimer(jdbc, jobRepository);
    }

    @Bean
    public RunLeaseRenewer runLeaseRenewer(NamedParameterJdbcTemplate jdbc) {
        return new RunLeaseRenewer(jdbc);
    }

    @Bean
    public RunCompletion runCompletion(NamedParameterJdbcTemplate jdbc) {
        return new RunCompletion(jdbc);
    }

    @Bean
    public ClaimRegistry claimRegistry() {
        return new ClaimRegistry();
    }

    @Bean
    public HeartbeatService heartbeatService(
            WorkerRegistry workerRegistry,
            RunLeaseRenewer leaseRenewer,
            ClaimRegistry claimRegistry,
            WorkerIdentity identity,
            WorkerProperties properties,
            Clock clock) {
        return new HeartbeatService(
                workerRegistry, leaseRenewer, claimRegistry, identity, properties, clock);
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
