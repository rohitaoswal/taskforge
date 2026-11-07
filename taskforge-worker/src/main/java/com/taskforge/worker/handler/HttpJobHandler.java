package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.HttpAllowListPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class HttpJobHandler implements JobHandler {

    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final HttpAllowListPolicy allowListPolicy;

    public HttpJobHandler(HttpAllowListPolicy allowListPolicy) {
        this.allowListPolicy = Objects.requireNonNull(allowListPolicy, "allowListPolicy must not be null");
    }

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.HTTP;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws Exception {
        URI uri = parseUri(context.params().get("url"));
        // Session D extension point: this host-only allow-list check is deliberately
        // minimal. The full policy must resolve every IPv4/IPv6 address, reject
        // private/loopback/link-local ranges and re-validate redirects before any
        // connection or redirect hop is opened.
        if (!allowListPolicy.isAllowed(uri)) {
            throw JobExecutionException.nonRetryable(
                    "HTTP target host is not allow-listed: " + String.valueOf(uri.getHost()));
        }
        String method = method(context.params());
        Map<String, String> headers = headers(context.params());
        String body = body(context.params());
        if (body != null
                && body.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) {
            throw JobExecutionException.nonRetryable("HTTP request body exceeds 1 MiB limit");
        }

        Duration timeout = Duration.ofSeconds(context.timeoutSeconds());
        HttpRequest.BodyPublisher bodyPublisher =
                body == null || body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(timeout);
            Map<String, String> lowerCaseNames = new LinkedHashMap<>();
            for (Map.Entry<String, String> header : headers.entrySet()) {
                builder.header(header.getKey(), header.getValue());
                lowerCaseNames.put(
                        header.getKey().toLowerCase(Locale.ROOT), header.getValue());
            }
            if (!lowerCaseNames.containsKey("idempotency-key")) {
                builder.header("Idempotency-Key", context.runId().toString());
            }
            if (!lowerCaseNames.containsKey("x-taskforge-job-id")) {
                builder.header("X-TaskForge-Job-Id", context.jobId().toString());
            }
            if (!lowerCaseNames.containsKey("x-taskforge-attempt-no")) {
                builder.header("X-TaskForge-Attempt-No", Integer.toString(context.attemptNo()));
            }
            builder.method(method, bodyPublisher);
            request = builder.build();
        } catch (IllegalArgumentException exception) {
            throw JobExecutionException.nonRetryable(
                    "HTTP request parameters are not valid", exception);
        }

        String target = safeTarget(uri);
        context.logger().info("Sending " + method + " " + target);
        try (HttpClient client =
                HttpClient.newBuilder()
                        .connectTimeout(timeout)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build()) {
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (HttpTimeoutException exception) {
                throw new JobExecutionException(
                        "HTTP request timed out after " + timeout.toSeconds() + "s", exception);
            } catch (IOException exception) {
                throw new JobExecutionException(
                        "HTTP request failed: " + describe(exception), exception);
            }

            int status = response.statusCode();
            try (InputStream stream = response.body()) {
                if (status < 200 || status >= 300) {
                    stream.readNBytes(1024);
                    context.logger().error("Received HTTP " + status + " from " + target);
                    boolean retryable = status == 429 || status >= 500;
                    throw new JobExecutionException(
                            "HTTP request failed with status " + status + " for " + target,
                            null,
                            retryable);
                }
                byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) {
                    throw JobExecutionException.nonRetryable(
                            "HTTP response body exceeds 1 MiB limit");
                }
                context.logger().info("Received HTTP " + status + " from " + target);
                return new JobExecutionResult(
                        "HTTP " + status, new String(bytes, StandardCharsets.UTF_8));
            }
        }
    }

    private static URI parseUri(Object rawUrl) throws JobExecutionException {
        if (!(rawUrl instanceof String url) || url.isBlank()) {
            throw JobExecutionException.nonRetryable("params.url is required");
        }
        try {
            URI uri = URI.create(url.trim());
            if (!uri.isAbsolute() || uri.getHost() == null || uri.getUserInfo() != null) {
                throw JobExecutionException.nonRetryable("params.url is not a valid HTTP URL");
            }
            return uri;
        } catch (IllegalArgumentException exception) {
            throw JobExecutionException.nonRetryable(
                    "params.url is not a valid HTTP URL", exception);
        }
    }

    private static String method(Map<String, Object> params) throws JobExecutionException {
        Object rawMethod = params.get("method");
        String method = rawMethod == null ? "GET" : String.valueOf(rawMethod);
        String normalized = method.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(normalized)) {
            throw JobExecutionException.nonRetryable(
                    "HTTP method is not supported: " + normalized);
        }
        return normalized;
    }

    private static Map<String, String> headers(Map<String, Object> params)
            throws JobExecutionException {
        Object rawHeaders = params.get("headers");
        if (rawHeaders == null) {
            return Map.of();
        }
        if (!(rawHeaders instanceof Map<?, ?> headers)) {
            throw JobExecutionException.nonRetryable("params.headers must be an object");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            if (!(entry.getKey() instanceof String name)
                    || !(entry.getValue() instanceof String value)) {
                throw JobExecutionException.nonRetryable(
                        "params.headers must contain string values");
            }
            result.put(name, value);
        }
        return result;
    }

    private static String body(Map<String, Object> params) throws JobExecutionException {
        Object rawBody = params.get("body");
        if (rawBody == null) {
            return null;
        }
        if (!(rawBody instanceof String body)) {
            throw JobExecutionException.nonRetryable("params.body must be a string");
        }
        return body;
    }

    private static String safeTarget(URI uri) {
        StringBuilder target = new StringBuilder();
        target.append(uri.getScheme().toLowerCase(Locale.ROOT)).append("://").append(uri.getHost());
        if (uri.getPort() >= 0) {
            target.append(':').append(uri.getPort());
        }
        if (uri.getPath() != null && !uri.getPath().isEmpty()) {
            target.append(uri.getPath());
        }
        return target.toString();
    }

    private static String describe(IOException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : exception.getClass().getSimpleName() + ": " + message;
    }
}
