package com.taskforge.worker.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.http")
public record HttpAllowListProperties(
        List<String> allowedHosts, boolean allowPrivateTargets, boolean allowAnyPublicHost) {

    public HttpAllowListProperties {
        allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts);
    }
}
