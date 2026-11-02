package com.taskforge.core.repository;

import com.taskforge.core.model.RunLog;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RunLogRepository extends JpaRepository<RunLog, Long> {

    List<RunLog> findByRunIdOrderByIdAsc(UUID runId);

    List<RunLog> findByAttemptIdOrderByIdAsc(Long attemptId);
}
