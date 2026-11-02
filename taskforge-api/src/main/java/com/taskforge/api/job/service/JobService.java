package com.taskforge.api.job.service;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.config.AuthenticatedUser;
import com.taskforge.api.job.dto.CreateJobRequest;
import com.taskforge.api.job.dto.JobResponse;
import com.taskforge.api.job.dto.JobRunResponse;
import com.taskforge.api.job.dto.PageResponse;
import com.taskforge.api.job.dto.SchedulePreviewResponse;
import com.taskforge.api.job.dto.UpdateJobRequest;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.scheduling.CronNextRunCalculator;
import com.taskforge.core.validation.JobConfigurationValidator;
import com.taskforge.core.validation.SecretRedactor;
import com.taskforge.core.validation.ValidatedJobConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JobService {

    public static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final int DEFAULT_RETRY_BACKOFF_SECONDS = 60;
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;

    private final JobRepository jobRepository;
    private final JobRunRepository jobRunRepository;
    private final JobConfigurationValidator configurationValidator;
    private final SecretRedactor secretRedactor;
    private final CronNextRunCalculator cronNextRunCalculator;
    private final Clock clock;

    public JobService(
            JobRepository jobRepository,
            JobRunRepository jobRunRepository,
            JobConfigurationValidator configurationValidator,
            SecretRedactor secretRedactor,
            CronNextRunCalculator cronNextRunCalculator,
            Clock clock) {
        this.jobRepository = jobRepository;
        this.jobRunRepository = jobRunRepository;
        this.configurationValidator = configurationValidator;
        this.secretRedactor = secretRedactor;
        this.cronNextRunCalculator = cronNextRunCalculator;
        this.clock = clock;
    }

    @Transactional
    public JobResponse create(CreateJobRequest request, AuthenticatedUser currentUser) {
        String name = request.name().trim();
        Instant now = clock.instant();
        ValidatedJobConfiguration configuration =
                configurationValidator.validate(
                        request.jobType(),
                        request.params(),
                        request.scheduleKind(),
                        request.cronExpression(),
                        request.oneTimeAt(),
                        request.timeZone(),
                        now,
                        true);
        if (jobRepository.existsByDeletedAtIsNullAndNameIgnoreCase(name)) {
            throw duplicateName();
        }
        Instant nextRunAt =
                cronNextRunCalculator.nextRunAt(
                        configuration.scheduleKind(),
                        configuration.cronExpression(),
                        configuration.oneTimeAt(),
                        configuration.timeZone(),
                        now);
        Job job =
                new Job(
                        UUID.randomUUID(),
                        name,
                        configuration.jobType(),
                        configuration.params(),
                        configuration.scheduleKind(),
                        configuration.cronExpression(),
                        configuration.oneTimeAt(),
                        configuration.timeZone(),
                        true,
                        valueOrDefault(request.maxAttempts(), DEFAULT_MAX_ATTEMPTS),
                        valueOrDefault(
                                request.retryBackoffSeconds(), DEFAULT_RETRY_BACKOFF_SECONDS),
                        valueOrDefault(request.timeoutSeconds(), DEFAULT_TIMEOUT_SECONDS),
                        nextRunAt,
                        currentUser.id(),
                        now);
        try {
            jobRepository.saveAndFlush(job);
        } catch (DataIntegrityViolationException exception) {
            throw duplicateName();
        }
        return JobResponse.from(job, secretRedactor);
    }

    @Transactional(readOnly = true)
    public PageResponse<JobResponse> list(int page, int requestedSize) {
        if (page < 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Page number must not be negative");
        }
        if (requestedSize < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_PAGE_SIZE", "Page size must be at least 1");
        }
        int size = Math.min(requestedSize, MAX_PAGE_SIZE);
        PageRequest pageable =
                PageRequest.of(
                        page, size, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id")));
        Page<Job> jobs = jobRepository.findByDeletedAtIsNull(pageable);
        List<JobResponse> content =
                jobs.getContent().stream()
                        .map(job -> JobResponse.from(job, secretRedactor))
                        .toList();
        return PageResponse.of(jobs, content);
    }

    @Transactional(readOnly = true)
    public JobResponse get(UUID id) {
        return JobResponse.from(findActiveJob(id), secretRedactor);
    }

    @Transactional
    public JobResponse update(UUID id, UpdateJobRequest request, AuthenticatedUser currentUser) {
        Job job = findActiveJobForUpdate(id);
        if (!Objects.equals(job.getVersion(), request.version())) {
            throw concurrentUpdate();
        }
        String name = request.name().trim();
        if (!job.getName().equalsIgnoreCase(name)
                && jobRepository.existsByDeletedAtIsNullAndNameIgnoreCaseAndIdNot(name, id)) {
            throw duplicateName();
        }
        Map<String, Object> restoredParams =
                secretRedactor.restoreRedacted(request.params(), job.getParams());
        boolean scheduleChanged = scheduleChanged(job, request);
        Instant now = clock.instant();
        ValidatedJobConfiguration configuration =
                configurationValidator.validate(
                        request.jobType(),
                        restoredParams,
                        request.scheduleKind(),
                        request.cronExpression(),
                        request.oneTimeAt(),
                        request.timeZone(),
                        now,
                        scheduleChanged);
        Instant nextRunAt =
                !job.isEnabled()
                        ? null
                        : scheduleChanged
                                ? cronNextRunCalculator.nextRunAt(
                                        configuration.scheduleKind(),
                                        configuration.cronExpression(),
                                        configuration.oneTimeAt(),
                                        configuration.timeZone(),
                                        now)
                                : job.getNextRunAt();
        job.updateConfiguration(
                name,
                configuration.jobType(),
                configuration.params(),
                configuration.scheduleKind(),
                configuration.cronExpression(),
                configuration.oneTimeAt(),
                configuration.timeZone(),
                valueOrDefault(request.maxAttempts(), job.getMaxAttempts()),
                valueOrDefault(request.retryBackoffSeconds(), job.getRetryBackoffSeconds()),
                valueOrDefault(request.timeoutSeconds(), job.getTimeoutSeconds()),
                nextRunAt,
                currentUser.id(),
                now);
        try {
            jobRepository.saveAndFlush(job);
        } catch (DataIntegrityViolationException exception) {
            throw duplicateName();
        }
        return JobResponse.from(job, secretRedactor);
    }

    @Transactional
    public JobResponse enable(UUID id, AuthenticatedUser currentUser) {
        Job job = findActiveJobForUpdate(id);
        Instant now = clock.instant();
        Instant nextRunAt =
                cronNextRunCalculator.nextRunAt(
                        job.getScheduleKind(),
                        job.getCronExpression(),
                        job.getOneTimeAt(),
                        job.getTimeZone(),
                        now);
        job.enable(currentUser.id(), now, nextRunAt);
        jobRepository.saveAndFlush(job);
        return JobResponse.from(job, secretRedactor);
    }

    @Transactional
    public JobResponse disable(UUID id, AuthenticatedUser currentUser) {
        Job job = findActiveJobForUpdate(id);
        job.disable(currentUser.id(), clock.instant());
        jobRepository.saveAndFlush(job);
        return JobResponse.from(job, secretRedactor);
    }

    @Transactional
    public void softDelete(UUID id, AuthenticatedUser currentUser) {
        Job job = findActiveJobForUpdate(id);
        job.softDelete(currentUser.id(), clock.instant());
        jobRepository.saveAndFlush(job);
    }

    @Transactional(readOnly = true)
    public SchedulePreviewResponse preview(UUID id, int requestedCount) {
        if (requestedCount < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PREVIEW_COUNT",
                    "Preview count must be at least 1");
        }
        int count = Math.min(requestedCount, CronNextRunCalculator.MAX_PREVIEW_COUNT);
        Job job = findActiveJob(id);
        List<Instant> nextRunTimes =
                cronNextRunCalculator.preview(
                        job.getScheduleKind(),
                        job.getCronExpression(),
                        job.getOneTimeAt(),
                        job.getTimeZone(),
                        count);
        return new SchedulePreviewResponse(
                job.getId(), job.getScheduleKind(), job.getTimeZone(), nextRunTimes);
    }

    @Transactional
    public JobRunResponse trigger(UUID id) {
        Job job =
                jobRepository
                        .findByIdForUpdate(id)
                        .orElseThrow(
                                () ->
                                        new ApiException(
                                                HttpStatus.NOT_FOUND,
                                                "JOB_NOT_FOUND",
                                                "Job not found"));
        if (job.getDeletedAt() != null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "JOB_DELETED", "Soft-deleted jobs cannot be triggered");
        }
        if (!job.isEnabled()) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "JOB_DISABLED", "Disabled jobs cannot be triggered");
        }

        Instant now = clock.instant();
        JobRun run =
                JobRun.pendingManual(
                        UUID.randomUUID(), job.getId(), job.getMaxAttempts(), now);
        jobRunRepository.saveAndFlush(run);
        return JobRunResponse.from(run);
    }

    private Job findActiveJob(UUID id) {
        return jobRepository
                .findByIdAndDeletedAtIsNull(id)
                .orElseThrow(
                        () ->
                                new ApiException(
                                        HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Job not found"));
    }

    private Job findActiveJobForUpdate(UUID id) {
        return jobRepository
                .findActiveByIdForUpdate(id)
                .orElseThrow(
                        () ->
                                new ApiException(
                                        HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Job not found"));
    }

    private static boolean scheduleChanged(Job job, UpdateJobRequest request) {
        String requestedCron = trimToNull(request.cronExpression());
        String requestedZone = request.timeZone().trim();
        return job.getScheduleKind() != request.scheduleKind()
                || !Objects.equals(job.getCronExpression(), requestedCron)
                || !Objects.equals(job.getOneTimeAt(), request.oneTimeAt())
                || !Objects.equals(job.getTimeZone(), requestedZone);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int valueOrDefault(Integer value, int defaultValue) {
        return value == null ? defaultValue : value;
    }

    private static ApiException duplicateName() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "DUPLICATE_JOB_NAME",
                "A job with this name already exists");
    }

    private static ApiException concurrentUpdate() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "CONCURRENT_UPDATE",
                "The job was modified by another request; reload and try again");
    }
}
