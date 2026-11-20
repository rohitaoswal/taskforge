package com.taskforge.core.repository;

import com.taskforge.core.model.RunDiagnosis;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RunDiagnosisRepository extends JpaRepository<RunDiagnosis, UUID> {

    Optional<RunDiagnosis> findByRunId(UUID runId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM RunDiagnosis d WHERE d.runId = :runId")
    Optional<RunDiagnosis> findByRunIdForUpdate(@Param("runId") UUID runId);
}
