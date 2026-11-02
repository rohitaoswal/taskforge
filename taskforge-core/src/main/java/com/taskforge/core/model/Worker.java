package com.taskforge.core.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "worker")
public class Worker {

    @Id
    @Column(name = "worker_id")
    private UUID workerId;

    @Column(nullable = false, length = 255)
    private String hostname;

    @Column(nullable = false)
    private int pid;

    @Column(nullable = false, length = 64)
    private String version;

    @Column(name = "started_at", nullable = false, updatable = false)
    private Instant startedAt;

    @Column(name = "last_heartbeat_at", nullable = false)
    private Instant lastHeartbeatAt;

    @Column(name = "stopped_at")
    private Instant stoppedAt;

    protected Worker() {
    }

    public static Worker started(
            UUID workerId,
            String hostname,
            int pid,
            String version,
            Instant startedAt) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(hostname, "hostname must not be null");
        Objects.requireNonNull(version, "version must not be null");
        Objects.requireNonNull(startedAt, "startedAt must not be null");

        Worker worker = new Worker();
        worker.workerId = workerId;
        worker.hostname = hostname;
        worker.pid = pid;
        worker.version = version;
        worker.startedAt = startedAt;
        worker.lastHeartbeatAt = startedAt;
        return worker;
    }

    public UUID getWorkerId() {
        return workerId;
    }

    public String getHostname() {
        return hostname;
    }

    public int getPid() {
        return pid;
    }

    public String getVersion() {
        return version;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public Instant getStoppedAt() {
        return stoppedAt;
    }
}
