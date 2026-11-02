package com.taskforge.core.repository;

import com.taskforge.core.model.JobRunAttempt;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobRunAttemptRepository extends JpaRepository<JobRunAttempt, Long> {

    List<JobRunAttempt> findByRunIdOrderByAttemptNoAsc(UUID runId);

    long countByRunId(UUID runId);
}
