package com.taskforge.worker.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.worker")
public record WorkerProperties(
        Boolean enabled,
        Duration pollInterval,
        Integer concurrency,
        Duration heartbeatInterval,
        Integer leaseSeconds,
        Duration reaperInterval,
        Integer reaperBatchSize,
        Integer maxBackoffSeconds,
        Integer maxAbandonedThreads,
        String version,
        Duration heartbeatStaleAfter) {

    public WorkerProperties {
        if (enabled == null) {
            enabled = true;
        }
        if (pollInterval == null) {
            pollInterval = Duration.ofSeconds(2);
        }
        if (concurrency == null) {
            concurrency = 1;
        }
        if (heartbeatInterval == null) {
            heartbeatInterval = Duration.ofSeconds(10);
        }
        if (leaseSeconds == null) {
            leaseSeconds = 30;
        }
        if (reaperInterval == null) {
            reaperInterval = Duration.ofSeconds(5);
        }
        if (reaperBatchSize == null) {
            reaperBatchSize = 20;
        }
        if (maxBackoffSeconds == null) {
            maxBackoffSeconds = 3600;
        }
        if (maxAbandonedThreads == null) {
            maxAbandonedThreads = 10;
        }
        if (version == null || version.isBlank()) {
            version = "0.1.0-SNAPSHOT";
        }
        if (heartbeatStaleAfter == null) {
            heartbeatStaleAfter = Duration.ofSeconds(30);
        }
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("taskforge.worker.poll-interval must be positive");
        }
        if (concurrency < 1 || concurrency > 64) {
            throw new IllegalArgumentException(
                    "taskforge.worker.concurrency must be between 1 and 64");
        }
        if (heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalArgumentException(
                    "taskforge.worker.heartbeat-interval must be positive");
        }
        if (leaseSeconds < 1) {
            throw new IllegalArgumentException(
                    "taskforge.worker.lease-seconds must be at least 1");
        }
        if (Duration.ofSeconds(leaseSeconds).compareTo(heartbeatInterval) <= 0) {
            throw new IllegalArgumentException(
                    "taskforge.worker.lease-seconds must be greater than heartbeat-interval");
        }
        if (heartbeatStaleAfter.isZero() || heartbeatStaleAfter.isNegative()) {
            throw new IllegalArgumentException(
                    "taskforge.worker.heartbeat-stale-after must be positive");
        }
        if (heartbeatStaleAfter.compareTo(heartbeatInterval) <= 0) {
            throw new IllegalArgumentException(
                    "taskforge.worker.heartbeat-stale-after must be greater than heartbeat-interval");
        }
        if (reaperInterval.isZero() || reaperInterval.isNegative()) {
            throw new IllegalArgumentException("taskforge.worker.reaper-interval must be positive");
        }
        if (reaperBatchSize < 1 || reaperBatchSize > 1000) {
            throw new IllegalArgumentException(
                    "taskforge.worker.reaper-batch-size must be between 1 and 1000");
        }
        if (maxBackoffSeconds < 0) {
            throw new IllegalArgumentException(
                    "taskforge.worker.max-backoff-seconds must not be negative");
        }
        if (maxAbandonedThreads < 0 || maxAbandonedThreads > 256) {
            throw new IllegalArgumentException(
                    "taskforge.worker.max-abandoned-threads must be between 0 and 256");
        }
    }

    public Duration leaseDuration() {
        return Duration.ofSeconds(leaseSeconds);
    }
}
