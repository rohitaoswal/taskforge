package com.taskforge.core.repository;

import com.taskforge.core.model.JobRun;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobRunRepository extends JpaRepository<JobRun, UUID> {

    long countByJobId(UUID jobId);
}
