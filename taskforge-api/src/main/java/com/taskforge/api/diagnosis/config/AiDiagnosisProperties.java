package com.taskforge.api.diagnosis.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.ai")
public record AiDiagnosisProperties(
        boolean enabled,
        String baseUrl,
        String model,
        Duration timeout,
        Duration cooldown,
        Integer maxInputBytes,
        Integer maxOutputChars,
        Integer maxLogLines,
        Integer maxOutputTokens,
        Integer maxConcurrentCalls,
        Integer maxQueuedCalls) {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(1);

    public AiDiagnosisProperties {
        baseUrl = baseUrl == null || baseUrl.isBlank() ? "http://localhost:11434" : baseUrl.trim();
        model = model == null || model.isBlank() ? "gemma2:2b" : model.trim();
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        cooldown = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
        maxInputBytes = maxInputBytes == null ? 16_384 : maxInputBytes;
        maxOutputChars = maxOutputChars == null ? 4_000 : maxOutputChars;
        maxLogLines = maxLogLines == null ? 100 : maxLogLines;
        maxOutputTokens = maxOutputTokens == null ? 800 : maxOutputTokens;
        maxConcurrentCalls = maxConcurrentCalls == null ? 2 : maxConcurrentCalls;
        maxQueuedCalls = maxQueuedCalls == null ? 4 : maxQueuedCalls;

        validateBaseUrl(baseUrl);
        if (model.length() > 255) {
            throw new IllegalArgumentException("taskforge.ai.model must be at most 255 characters");
        }
        if (timeout.compareTo(Duration.ofMillis(100)) < 0
                || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException(
                    "taskforge.ai.timeout must be between 100 milliseconds and 5 minutes");
        }
        if (cooldown.isNegative() || cooldown.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException(
                    "taskforge.ai.cooldown must be between 0 and 7 days");
        }
        if (maxInputBytes < 512 || maxInputBytes > 65_536) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-input-bytes must be between 512 and 65536");
        }
        if (maxOutputChars < 1 || maxOutputChars > 16_384) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-output-chars must be between 1 and 16384");
        }
        if (maxLogLines < 1 || maxLogLines > 1_000) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-log-lines must be between 1 and 1000");
        }
        if (maxOutputTokens < 1 || maxOutputTokens > 4_096) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-output-tokens must be between 1 and 4096");
        }
        if (maxConcurrentCalls < 1 || maxConcurrentCalls > 8) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-concurrent-calls must be between 1 and 8");
        }
        if (maxQueuedCalls < 0 || maxQueuedCalls > 100) {
            throw new IllegalArgumentException(
                    "taskforge.ai.max-queued-calls must be between 0 and 100");
        }
    }

    private static void validateBaseUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("taskforge.ai.base-url must be a valid URL");
        }
        if (uri.getScheme() == null
                || (!uri.getScheme().equalsIgnoreCase("http")
                        && !uri.getScheme().equalsIgnoreCase("https"))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "taskforge.ai.base-url must be an http(s) URL without credentials, query or fragment");
        }
    }
}
