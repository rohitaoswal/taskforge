package com.taskforge.api.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.taskforge.api.support.PostgresTestSupport;
import com.taskforge.api.support.TestHostResolverConfig;
import com.taskforge.core.model.AttemptStatus;
import com.taskforge.core.model.JobRunAttempt;
import com.taskforge.core.model.LogLevel;
import com.taskforge.core.model.RunLog;
import com.taskforge.core.model.Worker;
import com.taskforge.core.repository.JobRunAttemptRepository;
import com.taskforge.core.repository.RunLogRepository;
import com.taskforge.core.repository.WorkerRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(TestHostResolverConfig.class)
class SchemaConstraintIntegrationTest extends PostgresTestSupport {

    private static final Instant T = Instant.parse("2026-12-22T10:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JobRunAttemptRepository attemptRepository;

    @Autowired
    private RunLogRepository logRepository;

    @Autowired
    private WorkerRepository workerRepository;

    @BeforeEach
    void cleanDatabase() {
        deleteAllRows();
    }

    @AfterEach
    void cleanUpAfterTest() {
        deleteAllRows();
    }

    @Test
    void rejectsDuplicateScheduledOccurrenceButAllowsRepeatedManualRuns() {
        UUID user = insertUser();
        UUID cronJob = insertJob(user, "CRON", "0 0 * * * *", null, null, true);

        insertScheduledRun(cronJob, T);
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertScheduledRun(cronJob, T));

        UUID manualJob = insertJob(user, "MANUAL", null, null, null, true);
        insertManualRun(manualJob, T);
        insertManualRun(manualJob, T);

        Integer manualCount =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_run WHERE job_id = ? AND trigger_kind = 'MANUAL'",
                        Integer.class,
                        manualJob);
        assertEquals(2, manualCount);
    }

    @Test
    void rejectsRunningWithoutClaimTokenInvalidStateAndInvalidAttempts() {
        UUID user = insertUser();
        UUID worker = insertWorker();
        UUID job = insertJob(user, "MANUAL", null, null, null, true);
        UUID runId = insertManualRun(job, T);

        assertThrows(
                DataIntegrityViolationException.class,
                () ->
                        jdbc.update(
                                """
                                UPDATE job_run
                                SET state = 'RUNNING', claimed_by = ?, claim_token = NULL,
                                    lease_expires_at = ?, next_attempt_at = NULL
                                WHERE id = ?
                                """,
                                worker,
                                tstz(T.plusSeconds(30)),
                                runId));

        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertRunWithState(job, "CANCELLED"));

        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertAttempt(runId, 1, worker, UUID.randomUUID(), "BOGUS"));
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertAttempt(runId, 0, worker, UUID.randomUUID(), "RUNNING"));

        insertAttempt(runId, 1, worker, UUID.randomUUID(), "RUNNING");
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertAttempt(runId, 1, worker, UUID.randomUUID(), "RUNNING"));
    }

    @Test
    void rejectsInvalidJobScheduleFields() {
        UUID user = insertUser();

        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertJob(user, "CRON", null, null, null, true));
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertJob(user, "ONCE", null, null, null, true));
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertJob(user, "MANUAL", null, null, T, true));

        insertJob(user, "CRON", "0 0 * * * *", null, null, true);
        insertJob(user, "ONCE", null, T.plusSeconds(60), null, true);
        insertJob(user, "MANUAL", null, null, null, true);
    }

    @Test
    void enforcesRunLogAttemptOwnershipLevelAndMessageSize() {
        UUID user = insertUser();
        UUID worker = insertWorker();
        UUID job = insertJob(user, "MANUAL", null, null, null, true);
        UUID runOne = insertManualRun(job, T);
        UUID runTwo = insertManualRun(job, T);
        Long attemptOne = insertAttempt(runOne, 1, worker, UUID.randomUUID(), "RUNNING");

        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertLog(runTwo, attemptOne, "INFO", "mismatched run"));
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertLog(runOne, attemptOne, "DEBUG", "bad level"));
        String oversize = "x".repeat(16_385);
        assertThrows(
                DataIntegrityViolationException.class,
                () -> insertLog(runOne, attemptOne, "INFO", oversize));

        insertLog(runOne, attemptOne, "INFO", "a".repeat(16_384));
        Integer count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM run_log WHERE run_id = ?", Integer.class, runOne);
        assertEquals(1, count);
    }

    @Test
    void persistsAndReadsAttemptsAndLogsThroughCoreRepositories() {
        UUID user = insertUser();
        UUID worker = insertWorker();
        UUID job = insertJob(user, "MANUAL", null, null, null, true);
        UUID runId = insertManualRun(job, T);
        UUID claimToken = UUID.randomUUID();

        JobRunAttempt attempt =
                attemptRepository.saveAndFlush(
                        JobRunAttempt.started(
                                runId, 1, worker, claimToken, T, T.plusSeconds(30)));
        assertNotNull(attempt.getId());
        assertEquals(AttemptStatus.RUNNING, attempt.getStatus());

        RunLog first =
                logRepository.saveAndFlush(
                        RunLog.record(runId, attempt.getId(), T, LogLevel.INFO, "first"));
        RunLog second =
                logRepository.saveAndFlush(
                        RunLog.record(
                                runId,
                                attempt.getId(),
                                T.plusSeconds(1),
                                LogLevel.ERROR,
                                "second"));
        assertNotNull(first.getId());
        assertNotNull(second.getId());

        List<JobRunAttempt> attempts =
                attemptRepository.findByRunIdOrderByAttemptNoAsc(runId);
        assertEquals(1, attempts.size());
        assertEquals(claimToken, attempts.getFirst().getClaimToken());
        assertEquals(1L, attemptRepository.countByRunId(runId));
        assertEquals(
                List.of(first.getId(), second.getId()),
                logRepository.findByAttemptIdOrderByIdAsc(attempt.getId()).stream()
                        .map(RunLog::getId)
                        .toList());
        assertEquals(2, logRepository.findByRunIdOrderByIdAsc(runId).size());
    }

    @Test
    void persistsAndReadsWorkerThroughCoreRepository() {
        UUID workerId = UUID.randomUUID();
        workerRepository.saveAndFlush(
                Worker.started(workerId, "host-a", 4321, "0.1.0", T));

        Worker loaded = workerRepository.findById(workerId).orElseThrow();
        assertEquals("host-a", loaded.getHostname());
        assertEquals(4321, loaded.getPid());
        assertEquals("0.1.0", loaded.getVersion());
        assertEquals(T, loaded.getLastHeartbeatAt());
        assertNull(loaded.getStoppedAt());
    }

    private void deleteAllRows() {
        jdbc.update("DELETE FROM run_log");
        jdbc.update("DELETE FROM job_run_attempt");
        jdbc.update("DELETE FROM job_run");
        jdbc.update("DELETE FROM job");
        jdbc.update("DELETE FROM worker");
        jdbc.update("DELETE FROM app_user");
    }

    private UUID insertUser() {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO app_user (id, username, password_hash, role, created_at)
                VALUES (?, ?, ?, 'USER', ?)
                """,
                id,
                "user-" + id + "@example.com",
                "hash",
                tstz(T));
        return id;
    }

    private UUID insertWorker() {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO worker (worker_id, hostname, pid, version, started_at, last_heartbeat_at)
                VALUES (?, 'test-host', 1234, 'test', ?, ?)
                """,
                id,
                tstz(T),
                tstz(T));
        return id;
    }

    private UUID insertJob(
            UUID userId,
            String scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            Instant nextRunAt,
            boolean enabled) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO job (
                    id, name, job_type, params, schedule_kind, cron_expression,
                    one_time_at, time_zone, enabled, max_attempts,
                    retry_backoff_seconds, timeout_seconds, next_run_at,
                    created_by, updated_by, version, created_at, updated_at
                ) VALUES (
                    ?, ?, 'REPORT', CAST(? AS jsonb), ?, ?,
                    ?, 'UTC', ?, 3,
                    60, 60, ?,
                    ?, ?, 0, ?, ?
                )
                """,
                id,
                "schema-job-" + id,
                "{\"reportName\":\"summary\"}",
                scheduleKind,
                cronExpression,
                orNull(oneTimeAt),
                enabled,
                orNull(nextRunAt),
                userId,
                userId,
                tstz(T),
                tstz(T));
        return id;
    }

    private UUID insertScheduledRun(UUID jobId, Instant scheduledFor) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, scheduled_for, state, attempt_count,
                    max_attempts, next_attempt_at, created_at, updated_at
                ) VALUES (?, ?, 'SCHEDULED', ?, 'PENDING', 0, 3, ?, ?, ?)
                """,
                id,
                jobId,
                tstz(scheduledFor),
                tstz(T),
                tstz(T),
                tstz(T));
        return id;
    }

    private UUID insertManualRun(UUID jobId, Instant at) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, scheduled_for, state, attempt_count,
                    max_attempts, next_attempt_at, created_at, updated_at
                ) VALUES (?, ?, 'MANUAL', NULL, 'PENDING', 0, 3, ?, ?, ?)
                """,
                id,
                jobId,
                tstz(at),
                tstz(at),
                tstz(at));
        return id;
    }

    private void insertRunWithState(UUID jobId, String state) {
        jdbc.update(
                """
                INSERT INTO job_run (
                    id, job_id, trigger_kind, scheduled_for, state, attempt_count,
                    max_attempts, next_attempt_at, created_at, updated_at
                ) VALUES (?, ?, 'SCHEDULED', ?, ?, 0, 3, ?, ?, ?)
                """,
                UUID.randomUUID(),
                jobId,
                tstz(T),
                state,
                tstz(T),
                tstz(T),
                tstz(T));
    }

    private Long insertAttempt(
            UUID runId,
            int attemptNo,
            UUID workerId,
            UUID claimToken,
            String status) {
        return jdbc.queryForObject(
                """
                INSERT INTO job_run_attempt (
                    run_id, attempt_no, worker_id, claim_token, status,
                    started_at, heartbeat_at, lease_expires_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                Long.class,
                runId,
                attemptNo,
                workerId,
                claimToken,
                status,
                tstz(T),
                tstz(T),
                tstz(T.plusSeconds(30)));
    }

    private void insertLog(UUID runId, Long attemptId, String level, String message) {
        jdbc.update(
                """
                INSERT INTO run_log (run_id, attempt_id, ts, level, message)
                VALUES (?, ?, ?, ?, ?)
                """,
                runId,
                attemptId,
                tstz(T),
                level,
                message);
    }

    private static OffsetDateTime orNull(Instant instant) {
        return instant == null ? null : tstz(instant);
    }

    private static OffsetDateTime tstz(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
