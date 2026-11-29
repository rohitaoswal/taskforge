package com.taskforge.api.execution.service;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.execution.dto.RunDetailResponse;
import com.taskforge.api.execution.dto.RunLogResponse;
import com.taskforge.api.job.dto.JobRunResponse;
import com.taskforge.api.job.dto.PageResponse;
import com.taskforge.core.model.Job;
import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.model.RunState;
import com.taskforge.core.persistence.JobRunSummary;
import com.taskforge.core.repository.JobRepository;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.JobRunRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.validation.SecretRedactor;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RunHistoryService {

    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_OUTPUT_DOWNLOAD_BYTES = 1024 * 1024;

    private final JobRepository jobRepository;
    private final JobRunRepository jobRunRepository;
    private final JobRunAttemptRepository attemptRepository;
    private final RunLogRepository runLogRepository;
    private final SecretRedactor secretRedactor;

    public RunHistoryService(
            JobRepository jobRepository,
            JobRunRepository jobRunRepository,
            JobRunAttemptRepository attemptRepository,
            RunLogRepository runLogRepository,
            SecretRedactor secretRedactor) {
        this.jobRepository = Objects.requireNonNull(jobRepository, "jobRepository must not be null");
        this.jobRunRepository =
                Objects.requireNonNull(jobRunRepository, "jobRunRepository must not be null");
        this.attemptRepository =
                Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.runLogRepository =
                Objects.requireNonNull(runLogRepository, "runLogRepository must not be null");
        this.secretRedactor =
                Objects.requireNonNull(secretRedactor, "secretRedactor must not be null");
    }

    @Transactional(readOnly = true)
    public PageResponse<JobRunResponse> listRuns(
            UUID jobId, int page, int requestedSize, RunState state) {
        int size = validatePaging(page, requestedSize);
        if (!jobRepository.existsById(jobId)) {
            throw jobNotFound();
        }
        Pageable pageable =
                PageRequest.of(
                        page, size, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id")));
        Page<JobRunSummary> runs =
                state == null
                        ? jobRunRepository.findSummariesByJobId(jobId, pageable)
                        : jobRunRepository.findSummariesByJobIdAndState(jobId, state, pageable);
        List<JobRunResponse> content =
                runs.getContent().stream().map(JobRunResponse::from).toList();
        return PageResponse.of(runs, content);
    }

    @Transactional(readOnly = true)
    public RunDetailResponse getRun(UUID runId) {
        JobRun run =
                jobRunRepository
                        .findById(runId)
                        .orElseThrow(
                                () ->
                                        new ApiException(
                                                HttpStatus.NOT_FOUND,
                                                "RUN_NOT_FOUND",
                                                "Run not found"));
        return RunDetailResponse.from(
                run,
                attemptRepository.findByRunIdOrderByAttemptNoAsc(runId),
                secretRedactor);
    }

    @Transactional(readOnly = true)
    public RunOutputDownload getRunOutput(UUID runId) {
        JobRun run =
                jobRunRepository
                        .findById(runId)
                        .orElseThrow(
                                () ->
                                        new ApiException(
                                                HttpStatus.NOT_FOUND,
                                                "RUN_NOT_FOUND",
                                                "Run not found"));
        String raw = run.getResultOutput();
        if (raw == null || raw.isEmpty()) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND,
                    "RUN_OUTPUT_NOT_FOUND",
                    "Run has no stored output");
        }
        byte[] content = secretRedactor.redactText(raw).getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_OUTPUT_DOWNLOAD_BYTES) {
            throw new ApiException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "OUTPUT_TOO_LARGE",
                    "Run output exceeds the download size limit");
        }
        String jobName =
                jobRepository
                        .findById(run.getJobId())
                        .map(Job::getName)
                        .orElse("report");
        return new RunOutputDownload(safeFilename(jobName, runId), content);
    }

    static String safeFilename(String jobName, UUID runId) {
        String base = jobName == null ? "" : jobName.trim();
        base = base.replaceAll("[^A-Za-z0-9._-]+", "-");
        base = base.replaceAll("-{2,}", "-").replaceAll("^[-.]+|[-.]+$", "");
        if (base.length() > 80) {
            base = base.substring(0, 80).replaceAll("[-.]+$", "");
        }
        if (base.isEmpty()) {
            base = "report";
        }
        return base + "-" + runId + ".csv";
    }

    @Transactional(readOnly = true)
    public PageResponse<RunLogResponse> listLogs(UUID runId, int page, int requestedSize) {
        int size = validatePaging(page, requestedSize);
        if (!jobRunRepository.existsById(runId)) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Run not found");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Order.asc("id")));
        Page<RunLog> logs = runLogRepository.findByRunId(runId, pageable);
        List<RunLogResponse> content =
                logs.getContent().stream()
                        .map(log -> RunLogResponse.from(log, secretRedactor))
                        .toList();
        return PageResponse.of(logs, content);
    }

    private static int validatePaging(int page, int requestedSize) {
        if (page < 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Page number must not be negative");
        }
        if (requestedSize < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAGE_SIZE",
                    "Page size must be at least 1");
        }
        return Math.min(requestedSize, MAX_PAGE_SIZE);
    }

    private static ApiException jobNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Job not found");
    }

    public record RunOutputDownload(String filename, byte[] content) {
    }
}
