package com.taskforge.worker.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.UUID;

public record WorkerIdentity(UUID workerId, String hostname, int pid, String version) {

    public WorkerIdentity {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(hostname, "hostname must not be null");
        Objects.requireNonNull(version, "version must not be null");
    }

    public static WorkerIdentity current(String version) {
        Objects.requireNonNull(version, "version must not be null");
        return new WorkerIdentity(
                UUID.randomUUID(),
                localHostname(),
                (int) ProcessHandle.current().pid(),
                version);
    }

    private static String localHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException exception) {
            return "unknown-host";
        }
    }
}
