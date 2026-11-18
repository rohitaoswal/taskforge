package com.taskforge.api.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.api.request-limits")
public record ApiRequestLimitsProperties(
        Integer maxBodyBytes,
        Integer maxHeaderBytes,
        Integer maxHeaderCount,
        Integer maxHeaderValueLength) {

    public ApiRequestLimitsProperties {
        if (maxBodyBytes == null) {
            maxBodyBytes = 1024 * 1024;
        }
        if (maxHeaderBytes == null) {
            maxHeaderBytes = 16 * 1024;
        }
        if (maxHeaderCount == null) {
            maxHeaderCount = 100;
        }
        if (maxHeaderValueLength == null) {
            maxHeaderValueLength = 4096;
        }
        if (maxBodyBytes < 1 || maxBodyBytes > 16 * 1024 * 1024) {
            throw new IllegalArgumentException(
                    "taskforge.api.request-limits.max-body-bytes must be between 1 and 16777216");
        }
        if (maxHeaderBytes < 1 || maxHeaderBytes > 1024 * 1024) {
            throw new IllegalArgumentException(
                    "taskforge.api.request-limits.max-header-bytes must be between 1 and 1048576");
        }
        if (maxHeaderCount < 1 || maxHeaderCount > 1000) {
            throw new IllegalArgumentException(
                    "taskforge.api.request-limits.max-header-count must be between 1 and 1000");
        }
        if (maxHeaderValueLength < 1 || maxHeaderValueLength > 64 * 1024) {
            throw new IllegalArgumentException(
                    "taskforge.api.request-limits.max-header-value-length must be between 1 and 65536");
        }
    }
}
