package com.taskforge.core.repository;

import com.taskforge.core.model.JobRun;
import com.taskforge.core.model.RunState;
import com.taskforge.core.persistence.JobRunSummary;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRunRepository extends JpaRepository<JobRun, UUID> {

    long countByJobId(UUID jobId);

    @Query(
            value =
                    """
                    SELECT new com.taskforge.core.persistence.JobRunSummary(
                        r.id, r.jobId, r.triggerKind, r.scheduledFor, r.state,
                        r.attemptCount, r.maxAttempts, r.nextAttemptAt, r.startedAt,
                        r.finishedAt, r.createdAt, r.updatedAt)
                    FROM JobRun r
                    WHERE r.jobId = :jobId
                    """,
            countQuery = "SELECT COUNT(r) FROM JobRun r WHERE r.jobId = :jobId")
    Page<JobRunSummary> findSummariesByJobId(
            @Param("jobId") UUID jobId, Pageable pageable);

    @Query(
            value =
                    """
                    SELECT new com.taskforge.core.persistence.JobRunSummary(
                        r.id, r.jobId, r.triggerKind, r.scheduledFor, r.state,
                        r.attemptCount, r.maxAttempts, r.nextAttemptAt, r.startedAt,
                        r.finishedAt, r.createdAt, r.updatedAt)
                    FROM JobRun r
                    WHERE r.jobId = :jobId
                      AND r.state = :state
                    """,
            countQuery =
                    "SELECT COUNT(r) FROM JobRun r WHERE r.jobId = :jobId AND r.state = :state")
    Page<JobRunSummary> findSummariesByJobIdAndState(
            @Param("jobId") UUID jobId,
            @Param("state") RunState state,
            Pageable pageable);

    @Modifying
    @Query(
            value =
                    """
                    INSERT INTO job_run (
                        id, job_id, trigger_kind, scheduled_for, state, attempt_count,
                        max_attempts, next_attempt_at, created_at, updated_at
                    ) VALUES (
                        :id, :jobId, 'SCHEDULED', :scheduledFor, 'PENDING', 0,
                        :maxAttempts, :nextAttemptAt, :createdAt, :createdAt
                    )
                    ON CONFLICT (job_id, scheduled_for) WHERE scheduled_for IS NOT NULL
                    DO NOTHING
                    """,
            nativeQuery = true)
    int insertScheduledRunIfAbsent(
            @Param("id") UUID id,
            @Param("jobId") UUID jobId,
            @Param("scheduledFor") Instant scheduledFor,
            @Param("maxAttempts") int maxAttempts,
            @Param("nextAttemptAt") Instant nextAttemptAt,
            @Param("createdAt") Instant createdAt);
}
