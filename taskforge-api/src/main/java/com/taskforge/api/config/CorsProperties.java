package com.taskforge.api.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.cors")
public record CorsProperties(List<String> allowedOrigins) {

    public CorsProperties {
        List<String> configured = allowedOrigins == null ? List.of() : allowedOrigins;
        if (configured.isEmpty()) {
            configured = List.of("http://localhost:5173");
        }
        List<String> normalized = new ArrayList<>();
        for (String origin : configured) {
            normalized.add(normalizeOrigin(origin));
        }
        allowedOrigins = List.copyOf(normalized);
    }

    private static String normalizeOrigin(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("CORS allowed origins must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.contains("*")) {
            throw new IllegalStateException("Wildcard CORS origins are not allowed");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Invalid CORS origin: " + trimmed, exception);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || (uri.getPath() != null && !uri.getPath().isEmpty() && !uri.getPath().equals("/"))) {
            throw new IllegalStateException("CORS origin must be an http(s) origin: " + trimmed);
        }
        StringBuilder origin = new StringBuilder(scheme.toLowerCase()).append("://").append(uri.getHost());
        if (uri.getPort() >= 0) {
            origin.append(':').append(uri.getPort());
        }
        return origin.toString();
    }
}
