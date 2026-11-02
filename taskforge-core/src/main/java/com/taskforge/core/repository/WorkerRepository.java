package com.taskforge.core.repository;

import com.taskforge.core.model.Worker;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkerRepository extends JpaRepository<Worker, UUID> {
}
