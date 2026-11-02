package com.taskforge.core.repository;

import com.taskforge.core.model.Job;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRepository extends JpaRepository<Job, UUID> {

    Optional<Job> findByIdAndDeletedAtIsNull(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id and j.deletedAt is null")
    Optional<Job> findActiveByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    Optional<Job> findByIdForUpdate(@Param("id") UUID id);

    Page<Job> findByDeletedAtIsNull(Pageable pageable);

    boolean existsByDeletedAtIsNullAndNameIgnoreCase(String name);

    boolean existsByDeletedAtIsNullAndNameIgnoreCaseAndIdNot(String name, UUID id);

    @Query(
            value =
                    """
                    SELECT * FROM job
                    WHERE enabled = TRUE
                      AND deleted_at IS NULL
                      AND next_run_at IS NOT NULL
                      AND next_run_at <= :referenceInstant
                    ORDER BY next_run_at, id
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true)
    List<Job> findDueJobsForMaterialization(
            @Param("referenceInstant") Instant referenceInstant,
            @Param("batchSize") int batchSize);
}
