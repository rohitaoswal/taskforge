package com.taskforge.api.worker.service;

import com.taskforge.api.config.ApiException;
import com.taskforge.api.job.dto.PageResponse;
import com.taskforge.api.worker.dto.WorkerResponse;
import com.taskforge.api.worker.dto.WorkerStatus;
import com.taskforge.core.persistence.WorkerDirectory;
import com.taskforge.core.persistence.WorkerSummary;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WorkerService {

    public static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_HEARTBEAT_SECONDS = 10;

    private final WorkerDirectory workerDirectory;
    private final Clock clock;
    private final Duration staleAfter;

    public WorkerService(
            WorkerDirectory workerDirectory,
            Clock clock,
            @Value("${taskforge.workers.heartbeat-interval-seconds:10}") int heartbeatIntervalSeconds) {
        this.workerDirectory =
                Objects.requireNonNull(workerDirectory, "workerDirectory must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (heartbeatIntervalSeconds < 1) {
            throw new IllegalArgumentException(
                    "taskforge.workers.heartbeat-interval-seconds must be positive");
        }
        this.staleAfter = Duration.ofSeconds(heartbeatIntervalSeconds * 3L);
    }

    @Transactional(readOnly = true)
    public PageResponse<WorkerResponse> list(int page, int requestedSize) {
        int size = validatePaging(page, requestedSize);
        Pageable pageable = PageRequest.of(page, size);
        Page<WorkerSummary> workers = workerDirectory.list(pageable);
        Instant now = clock.instant();
        List<WorkerResponse> content =
                workers.getContent().stream()
                        .map(worker -> WorkerResponse.from(worker, status(worker, now)))
                        .toList();
        return PageResponse.of(workers, content);
    }

    WorkerStatus status(WorkerSummary worker, Instant now) {
        if (worker.stoppedAt() != null) {
            return WorkerStatus.STOPPED;
        }
        if (worker.lastHeartbeatAt() == null
                || worker.lastHeartbeatAt().isBefore(now.minus(staleAfter))) {
            return WorkerStatus.STALE;
        }
        return WorkerStatus.LIVE;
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
}
