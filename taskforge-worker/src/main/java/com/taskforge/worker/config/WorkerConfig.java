package com.taskforge.worker.config;

import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunCompletion;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.ReportDataReader;
import com.taskforge.core.persistence.RunReaper;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.time.DatabaseTimeSource;
import com.taskforge.core.time.TimeSource;
import com.taskforge.core.validation.HostResolver;
import com.taskforge.core.validation.HttpAllowListPolicy;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.worker.WorkerRuntime;
import com.taskforge.worker.execution.AbandonedThreadBudget;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.handler.EmailJobHandler;
import com.taskforge.worker.handler.HttpJobHandler;
import com.taskforge.worker.handler.JobHandlerRegistry;
import com.taskforge.worker.handler.ReportJobHandler;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration
@EnableConfigurationProperties(
        {WorkerProperties.class, HttpAllowListProperties.class, MailProperties.class})
public class WorkerConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public TimeSource timeSource(NamedParameterJdbcTemplate jdbc) {
        return new DatabaseTimeSource(jdbc);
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
    public RunReaper runReaper(NamedParameterJdbcTemplate jdbc) {
        return new RunReaper(jdbc);
    }

    @Bean
    public LeaseReaper leaseReaper(
            RunReaper runReaper,
            WorkerRegistry workerRegistry,
            WorkerProperties properties,
            TimeSource timeSource) {
        return new LeaseReaper(runReaper, workerRegistry, properties, timeSource);
    }

    @Bean
    public ClaimRegistry claimRegistry() {
        return new ClaimRegistry();
    }

    @Bean
    public HostResolver httpHostResolver() {
        return HostResolver.system();
    }

    @Bean
    public HttpAllowListPolicy httpAllowListPolicy(
            HttpAllowListProperties properties, HostResolver hostResolver) {
        return new HttpAllowListPolicy(
                properties.allowedHosts(),
                properties.allowPrivateTargets(),
                properties.allowAnyPublicHost(),
                hostResolver);
    }

    @Bean
    public SecretRedactor secretRedactor() {
        return new SecretRedactor();
    }

    @Bean
    public ReportDataReader reportDataReader(NamedParameterJdbcTemplate jdbc) {
        return new ReportDataReader(jdbc);
    }

    @Bean
    public JobHandlerRegistry jobHandlerRegistry(
            HttpAllowListPolicy allowListPolicy,
            MailProperties mailProperties,
            ReportDataReader reportDataReader) {
        return new JobHandlerRegistry(
                List.of(
                        new HttpJobHandler(allowListPolicy),
                        new EmailJobHandler(mailProperties),
                        new ReportJobHandler(reportDataReader)));
    }

    @Bean
    public RunExecutionService runExecutionService(
            JobHandlerRegistry handlerRegistry,
            RunCompletion runCompletion,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor,
            ClaimRegistry claimRegistry,
            TimeSource timeSource,
            WorkerProperties properties,
            AbandonedThreadBudget abandonedThreadBudget) {
        return new RunExecutionService(
                handlerRegistry,
                runCompletion,
                runLogRepository,
                secretRedactor,
                claimRegistry,
                timeSource,
                properties.maxBackoffSeconds(),
                abandonedThreadBudget);
    }

    @Bean
    public AbandonedThreadBudget abandonedThreadBudget(WorkerProperties properties) {
        return new AbandonedThreadBudget(properties.maxAbandonedThreads());
    }

    @Bean
    public HeartbeatService heartbeatService(
            WorkerRegistry workerRegistry,
            RunLeaseRenewer leaseRenewer,
            ClaimRegistry claimRegistry,
            WorkerIdentity identity,
            WorkerProperties properties,
            TimeSource timeSource) {
        return new HeartbeatService(
                workerRegistry, leaseRenewer, claimRegistry, identity, properties, timeSource);
    }

    @Bean
    public WorkerRuntime workerRuntime(
            WorkerProperties properties,
            WorkerIdentity identity,
            WorkerRegistry workerRegistry,
            HeartbeatService heartbeatService,
            LeaseReaper leaseReaper,
            RunClaimer runClaimer,
            RunExecutionService executionService,
            ClaimRegistry claimRegistry,
            TimeSource timeSource,
            AbandonedThreadBudget abandonedThreadBudget) {
        return new WorkerRuntime(
                properties,
                identity,
                workerRegistry,
                heartbeatService,
                leaseReaper,
                runClaimer,
                executionService,
                claimRegistry,
                timeSource,
                abandonedThreadBudget);
    }
}
