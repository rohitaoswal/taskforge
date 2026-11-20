package com.taskforge.core.repository;

import com.taskforge.core.model.RunDiagnosis;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RunDiagnosisRepository extends JpaRepository<RunDiagnosis, UUID> {

    Optional<RunDiagnosis> findByRunId(UUID runId);
}
