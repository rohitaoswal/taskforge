package com.taskforge.worker.health;

import com.taskforge.worker.WorkerRuntime;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WorkerHealthController {

    private final WorkerRuntime workerRuntime;

    public WorkerHealthController(WorkerRuntime workerRuntime) {
        this.workerRuntime = workerRuntime;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean healthy = workerRuntime.isHealthy();
        Map<String, Object> body =
                Map.of(
                        "status", healthy ? "UP" : "UNHEALTHY",
                        "acceptingClaims", workerRuntime.isAcceptingClaims(),
                        "abandonedThreads", workerRuntime.abandonedThreadCount(),
                        "maxAbandonedThreads", workerRuntime.maxAbandonedThreads());
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(body);
    }
}
