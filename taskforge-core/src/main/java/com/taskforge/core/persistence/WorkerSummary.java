package com.taskforge.core.persistence;

import java.time.Instant;
import java.util.UUID;

public record WorkerSummary(
        UUID workerId,
        String hostname,
        int pid,
        String version,
        Instant startedAt,
        Instant lastHeartbeatAt,
        Instant stoppedAt,
        int currentRunCount) {
}
