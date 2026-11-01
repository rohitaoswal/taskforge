package com.taskforge.api.auth.dto;

import java.time.Instant;

public record AuthResponse(
        String token,
        String tokenType,
        long expiresInSeconds,
        Instant expiresAt,
        UserResponse user) {
}
