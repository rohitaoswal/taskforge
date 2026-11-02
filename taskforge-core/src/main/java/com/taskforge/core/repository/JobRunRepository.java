package com.taskforge.core.repository;

import com.taskforge.core.model.JobRun;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRunRepository extends JpaRepository<JobRun, UUID> {

    long countByJobId(UUID jobId);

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
