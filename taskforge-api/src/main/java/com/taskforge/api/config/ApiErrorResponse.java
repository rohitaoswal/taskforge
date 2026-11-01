package com.taskforge.api.config;

import java.time.Instant;
import java.util.Map;

public record ApiErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        Map<String, String> fieldErrors) {

    public static ApiErrorResponse of(
            Instant timestamp, int status, String code, String message, String path) {
        return new ApiErrorResponse(timestamp, status, code, message, path, Map.of());
    }
}
