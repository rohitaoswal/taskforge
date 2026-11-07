package com.taskforge.worker.heartbeat;

import com.taskforge.core.execution.ClaimedRun;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.ActiveClaim;
import com.taskforge.worker.execution.ClaimRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HeartbeatService {

    private static final Logger log = LoggerFactory.getLogger(HeartbeatService.class);

    private final WorkerRegistry workerRegistry;
    private final RunLeaseRenewer leaseRenewer;
    private final ClaimRegistry claimRegistry;
    private final WorkerIdentity identity;
    private final WorkerProperties properties;
    private final Clock clock;

    public HeartbeatService(
            WorkerRegistry workerRegistry,
            RunLeaseRenewer leaseRenewer,
            ClaimRegistry claimRegistry,
            WorkerIdentity identity,
            WorkerProperties properties,
            Clock clock) {
        this.workerRegistry = Objects.requireNonNull(workerRegistry, "workerRegistry must not be null");
        this.leaseRenewer = Objects.requireNonNull(leaseRenewer, "leaseRenewer must not be null");
        this.claimRegistry = Objects.requireNonNull(claimRegistry, "claimRegistry must not be null");
        this.identity = Objects.requireNonNull(identity, "identity must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public void register() {
        workerRegistry.register(
                identity.workerId(),
                identity.hostname(),
                identity.pid(),
                identity.version(),
                clock.instant());
    }

    public void heartbeatOnce() {
        Instant now = clock.instant();
        int updated = workerRegistry.touchHeartbeat(identity.workerId(), now);
        if (updated == 0) {
            log.debug(
                    "Worker {} heartbeat row missing or stopped; registering it again",
                    identity.workerId());
            workerRegistry.register(
                    identity.workerId(),
                    identity.hostname(),
                    identity.pid(),
                    identity.version(),
                    now);
        }
        for (ActiveClaim claim : claimRegistry.snapshot()) {
            ClaimedRun run = claim.claimedRun();
            boolean renewed =
                    leaseRenewer.renew(
                            run.runId(),
                            run.attemptId(),
                            identity.workerId(),
                            run.claimToken(),
                            properties.leaseDuration(),
                            now);
            if (!renewed) {
                if (claimRegistry.unregister(run.runId())) {
                    claim.markClaimLost();
                    log.warn("Lease renewal failed for run {}; claim is lost", run.runId());
                }
            }
        }
    }
}
