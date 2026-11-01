package com.taskforge.api.config;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.security.jwt")
public record JwtProperties(String secret, long expirySeconds) {

    public JwtProperties {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("TASKFORGE_JWT_SECRET must be configured");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("TASKFORGE_JWT_SECRET must be at least 32 bytes");
        }
        if (expirySeconds <= 0) {
            throw new IllegalStateException("TASKFORGE_JWT_EXPIRY_SECONDS must be positive");
        }
    }
}
