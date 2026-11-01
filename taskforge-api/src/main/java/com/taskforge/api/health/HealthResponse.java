package com.taskforge.api.health;

import java.time.Instant;

public record HealthResponse(String status, String database, Instant timestamp) {

    public static HealthResponse up(Instant timestamp) {
        return new HealthResponse("UP", "UP", timestamp);
    }

    public static HealthResponse down(Instant timestamp) {
        return new HealthResponse("DOWN", "DOWN", timestamp);
    }
}
