package com.taskforge.api.worker.dto;

import com.taskforge.core.persistence.WorkerSummary;
import java.time.Instant;
import java.util.UUID;

public record WorkerResponse(
        UUID id,
        String hostname,
        int pid,
        String version,
        Instant startedAt,
        WorkerStatus status,
        Instant lastHeartbeatAt,
        Instant stoppedAt,
        int currentRunCount) {

    public static WorkerResponse from(WorkerSummary worker, WorkerStatus status) {
        return new WorkerResponse(
                worker.workerId(),
                worker.hostname(),
                worker.pid(),
                worker.version(),
                worker.startedAt(),
                status,
                worker.lastHeartbeatAt(),
                worker.stoppedAt(),
                worker.currentRunCount());
    }
}
