package com.taskforge.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.model.Worker;
import com.taskforge.core.persistence.RunClaimer;
import com.taskforge.core.persistence.RunLeaseRenewer;
import com.taskforge.core.persistence.WorkerRegistry;
import com.taskforge.core.repository.WorkerRepository;
import com.taskforge.worker.config.WorkerIdentity;
import com.taskforge.worker.config.WorkerProperties;
import com.taskforge.worker.execution.ClaimRegistry;
import com.taskforge.worker.execution.RunExecutionService;
import com.taskforge.worker.heartbeat.HeartbeatService;
import com.taskforge.worker.recovery.LeaseReaper;
import com.taskforge.worker.support.Await;
import com.taskforge.worker.support.MutableClock;
import com.taskforge.worker.support.MutableClockConfig;
import com.taskforge.worker.support.PostgresTestSupport;
import com.taskforge.core.time.ClockTimeSource;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(MutableClockConfig.class)
class WorkerLifecycleIntegrationTest extends PostgresTestSupport {

    private static final Instant NOW = MutableClockConfig.INITIAL;

    @Autowired
    private WorkerRegistry workerRegistry;

    @Autowired
    private WorkerRepository workerRepository;

    @Autowired
    private RunLeaseRenewer leaseRenewer;

    @Autowired
    private ClaimRegistry claimRegistry;

    @Autowired
    private RunClaimer runClaimer;

    @Autowired
    private RunExecutionService runExecutionService;

    @Autowired
    private LeaseReaper leaseReaper;

    @Autowired
    private MutableClock clock;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanWorkers() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
        clock.set(NOW);
    }

    @Test
    void registryWritesHeartbeatsAndStopsWorkers() {
        UUID workerId = UUID.randomUUID();
        workerRegistry.register(workerId, "worker-host", 4321, "1.0.0", NOW);

        Worker registered = workerRepository.findById(workerId).orElseThrow();
        assertEquals("worker-host", registered.getHostname());
        assertEquals(4321, registered.getPid());
        assertEquals("1.0.0", registered.getVersion());
        assertEquals(NOW, registered.getStartedAt());
        assertEquals(NOW, registered.getLastHeartbeatAt());
        assertNull(registered.getStoppedAt());

        Instant later = NOW.plusSeconds(5);
        assertEquals(1, workerRegistry.touchHeartbeat(workerId, later));
        assertEquals(
                later, workerRepository.findById(workerId).orElseThrow().getLastHeartbeatAt());

        Instant stoppedAt = NOW.plusSeconds(10);
        assertEquals(1, workerRegistry.markStopped(workerId, stoppedAt));
        assertEquals(
                stoppedAt, workerRepository.findById(workerId).orElseThrow().getStoppedAt());

        assertEquals(0, workerRegistry.touchHeartbeat(workerId, stoppedAt.plusSeconds(1)));
        assertEquals(0, workerRegistry.markStopped(workerId, stoppedAt.plusSeconds(1)));
    }

    @Test
    void markStaleWorkersMarksOnlyWorkersBeyondThreshold() {
        UUID old = UUID.randomUUID();
        UUID fresh = UUID.randomUUID();
        workerRegistry.register(old, "old-host", 1, "1.0", NOW.minusSeconds(60));
        workerRegistry.register(fresh, "fresh-host", 2, "1.0", NOW.minusSeconds(1));

        int marked = workerRegistry.markStaleWorkers(NOW.minusSeconds(30), NOW);

        assertEquals(1, marked);
        assertEquals(NOW, workerRepository.findById(old).orElseThrow().getStoppedAt());
        assertNull(workerRepository.findById(fresh).orElseThrow().getStoppedAt());
    }

    @Test
    void runtimeRegistersHeartbeatsPeriodicallyAndMarksStoppedOnShutdown() {
        WorkerProperties properties =
                new WorkerProperties(
                        true,
                        Duration.ofSeconds(1),
                        1,
                        Duration.ofMillis(50),
                        1,
                        Duration.ofSeconds(1),
                        20,
                        3600,
                        10,
                        "test",
                        Duration.ofSeconds(30));
        WorkerIdentity identity =
                new WorkerIdentity(UUID.randomUUID(), "runtime-host", 999, "test");
        HeartbeatService heartbeatService =
                new HeartbeatService(
                        workerRegistry,
                        leaseRenewer,
                        claimRegistry,
                        identity,
                        properties,
                        new ClockTimeSource(clock));
        WorkerRuntime runtime =
                new WorkerRuntime(
                        properties,
                        identity,
                        workerRegistry,
                        heartbeatService,
                        leaseReaper,
                        runClaimer,
                        runExecutionService,
                        claimRegistry,
                        new ClockTimeSource(clock));

        runtime.start();
        try {
            assertTrue(runtime.isRunning());
            assertTrue(runtime.isAcceptingClaims());
            assertNotNull(workerRepository.findById(identity.workerId()).orElseThrow());

            Instant nextHeartbeat = NOW.plusSeconds(1);
            clock.set(nextHeartbeat);
            Await.until(
                    "worker heartbeat to the new clock instant",
                    Duration.ofSeconds(5),
                    () ->
                            nextHeartbeat.equals(
                                    workerRepository
                                            .findById(identity.workerId())
                                            .orElseThrow()
                                            .getLastHeartbeatAt()));
        } finally {
            runtime.shutdown();
        }

        assertFalse(runtime.isRunning());
        assertFalse(runtime.isAcceptingClaims());
        assertNotNull(workerRepository.findById(identity.workerId()).orElseThrow().getStoppedAt());
        runtime.shutdown();
    }

    @Test
    void heartbeatReRegistersWhenRowIsMissing() {
        WorkerProperties properties =
                new WorkerProperties(
                        true,
                        Duration.ofSeconds(1),
                        1,
                        Duration.ofSeconds(1),
                        5,
                        Duration.ofSeconds(1),
                        20,
                        3600,
                        10,
                        "test",
                        Duration.ofSeconds(30));
        WorkerIdentity identity =
                new WorkerIdentity(UUID.randomUUID(), "missing-host", 7, "test");
        HeartbeatService service =
                new HeartbeatService(
                        workerRegistry,
                        leaseRenewer,
                        claimRegistry,
                        identity,
                        properties,
                        new ClockTimeSource(clock));

        service.heartbeatOnce();

        Worker row = workerRepository.findById(identity.workerId()).orElseThrow();
        assertEquals("missing-host", row.getHostname());
        assertEquals(NOW, row.getLastHeartbeatAt());
    }

    @Test
    void identityUsesTheCurrentProcessAndGeneratesUniqueIds() {
        WorkerIdentity first = WorkerIdentity.current("test");
        WorkerIdentity second = WorkerIdentity.current("test");

        assertNotEquals(first.workerId(), second.workerId());
        assertEquals(ProcessHandle.current().pid(), first.pid());
        assertFalse(first.hostname().isBlank());
    }
}
