package com.taskforge.core.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "job")
public class Job {

    @Id
    private UUID id;

    @Column(nullable = false, length = 120)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "job_type", nullable = false, length = 20)
    private JobType jobType;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> params;

    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_kind", nullable = false, length = 20)
    private ScheduleKind scheduleKind;

    @Column(name = "cron_expression", length = 120)
    private String cronExpression;

    @Column(name = "one_time_at")
    private Instant oneTimeAt;

    @Column(name = "time_zone", nullable = false, length = 64)
    private String timeZone;

    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(name = "retry_backoff_seconds", nullable = false)
    private int retryBackoffSeconds;

    @Column(name = "timeout_seconds", nullable = false)
    private int timeoutSeconds;

    @Column(name = "next_run_at")
    private Instant nextRunAt;

    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;

    @Column(name = "updated_by", nullable = false)
    private UUID updatedBy;

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Job() {
    }

    public Job(
            UUID id,
            String name,
            JobType jobType,
            Map<String, Object> params,
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            boolean enabled,
            int maxAttempts,
            int retryBackoffSeconds,
            int timeoutSeconds,
            Instant nextRunAt,
            UUID createdBy,
            Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.jobType = Objects.requireNonNull(jobType, "jobType must not be null");
        this.params = copyParams(params);
        this.scheduleKind =
                Objects.requireNonNull(scheduleKind, "scheduleKind must not be null");
        this.cronExpression = cronExpression;
        this.oneTimeAt = oneTimeAt;
        this.timeZone = Objects.requireNonNull(timeZone, "timeZone must not be null");
        this.enabled = enabled;
        this.maxAttempts = maxAttempts;
        this.retryBackoffSeconds = retryBackoffSeconds;
        this.timeoutSeconds = timeoutSeconds;
        this.nextRunAt = nextRunAt;
        this.createdBy = Objects.requireNonNull(createdBy, "createdBy must not be null");
        this.updatedBy = createdBy;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.updatedAt = createdAt;
    }

    public void updateConfiguration(
            String name,
            JobType jobType,
            Map<String, Object> params,
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            int maxAttempts,
            int retryBackoffSeconds,
            int timeoutSeconds,
            Instant nextRunAt,
            UUID updatedBy,
            Instant updatedAt) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.jobType = Objects.requireNonNull(jobType, "jobType must not be null");
        this.params = copyParams(params);
        this.scheduleKind =
                Objects.requireNonNull(scheduleKind, "scheduleKind must not be null");
        this.cronExpression = cronExpression;
        this.oneTimeAt = oneTimeAt;
        this.timeZone = Objects.requireNonNull(timeZone, "timeZone must not be null");
        this.maxAttempts = maxAttempts;
        this.retryBackoffSeconds = retryBackoffSeconds;
        this.timeoutSeconds = timeoutSeconds;
        this.nextRunAt = nextRunAt;
        this.updatedBy = Objects.requireNonNull(updatedBy, "updatedBy must not be null");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public void enable(UUID updatedBy, Instant updatedAt, Instant nextRunAt) {
        this.enabled = true;
        this.nextRunAt = nextRunAt;
        this.updatedBy = Objects.requireNonNull(updatedBy, "updatedBy must not be null");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public void disable(UUID updatedBy, Instant updatedAt) {
        this.enabled = false;
        this.nextRunAt = null;
        this.updatedBy = Objects.requireNonNull(updatedBy, "updatedBy must not be null");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public void softDelete(UUID updatedBy, Instant deletedAt) {
        this.enabled = false;
        this.nextRunAt = null;
        this.updatedBy = Objects.requireNonNull(updatedBy, "updatedBy must not be null");
        this.updatedAt = Objects.requireNonNull(deletedAt, "deletedAt must not be null");
        this.deletedAt = deletedAt;
    }

    public void reschedule(Instant nextRunAt, Instant updatedAt) {
        this.nextRunAt = nextRunAt;
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    private static Map<String, Object> copyParams(Map<String, Object> params) {
        return new LinkedHashMap<>(Objects.requireNonNull(params, "params must not be null"));
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public JobType getJobType() {
        return jobType;
    }

    public Map<String, Object> getParams() {
        return Collections.unmodifiableMap(params);
    }

    public ScheduleKind getScheduleKind() {
        return scheduleKind;
    }

    public String getCronExpression() {
        return cronExpression;
    }

    public Instant getOneTimeAt() {
        return oneTimeAt;
    }

    public String getTimeZone() {
        return timeZone;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public int getRetryBackoffSeconds() {
        return retryBackoffSeconds;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public Instant getNextRunAt() {
        return nextRunAt;
    }

    public UUID getCreatedBy() {
        return createdBy;
    }

    public UUID getUpdatedBy() {
        return updatedBy;
    }

    public long getVersion() {
        return version;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
