package com.taskforge.core.repository;

import com.taskforge.core.model.RunLog;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface RunLogRepository extends JpaRepository<RunLog, Long> {

    List<RunLog> findByRunIdOrderByIdAsc(UUID runId);

    Page<RunLog> findByRunId(UUID runId, Pageable pageable);

    List<RunLog> findByRunIdOrderByIdDesc(UUID runId, Pageable pageable);

    List<RunLog> findByAttemptIdOrderByIdAsc(Long attemptId);

    @Transactional
    @Modifying
    @Query(
            value =
                    """
                    INSERT INTO run_log (run_id, attempt_id, ts, level, message)
                    SELECT a.run_id, a.id, :ts, :level, :message
                    FROM job_run_attempt a
                    JOIN job_run r
                      ON r.id = a.run_id
                     AND r.claim_token = a.claim_token
                    WHERE a.id = :attemptId
                      AND a.claim_token = :claimToken
                      AND a.status = 'RUNNING'
                      AND r.id = :runId
                      AND r.state = 'RUNNING'
                    """,
            nativeQuery = true)
    int insertFenced(
            @Param("runId") UUID runId,
            @Param("attemptId") long attemptId,
            @Param("claimToken") UUID claimToken,
            @Param("ts") Instant ts,
            @Param("level") String level,
            @Param("message") String message);
}
