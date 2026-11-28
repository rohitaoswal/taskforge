package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.HttpAllowListPolicy;
import com.taskforge.core.validation.HttpTargetDeniedException;
import com.taskforge.core.validation.ValidatedHttpTarget;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class HttpJobHandler implements JobHandler {

    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final HttpAllowListPolicy allowListPolicy;

    public HttpJobHandler(HttpAllowListPolicy allowListPolicy) {
        this.allowListPolicy =
                Objects.requireNonNull(allowListPolicy, "allowListPolicy must not be null");
    }

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.HTTP;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws Exception {
        URI currentUri = parseUri(context.params().get("url"));
        ValidatedHttpTarget target = validateTarget(currentUri);
        String method = method(context.params());
        String body = body(context.params());
        byte[] requestBody = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (requestBody.length > MAX_REQUEST_BYTES) {
            throw JobExecutionException.nonRetryable("HTTP request body exceeds 1 MiB limit");
        }
        Map<String, String> headers = outboundHeaders(context);
        Duration timeout = Duration.ofSeconds(context.timeoutSeconds());
        long deadline = deadlineNanos(timeout);
        int redirects = 0;

        while (true) {
            String safeTarget = safeTarget(currentUri);
            context.logger().info("Sending " + method + " " + safeTarget);
            PinnedHttpClient.Response response =
                    PinnedHttpClient.send(
                            target,
                            method,
                            headers,
                            requestBody,
                            remainingTimeout(timeout, deadline));
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                String location = response.headers().get("location");
                if (location == null || location.isBlank()) {
                    context.logger()
                            .error("Received HTTP " + status + " redirect without Location from " + safeTarget);
                    throw JobExecutionException.nonRetryable(
                            "HTTP redirect from " + safeTarget + " is missing a Location header");
                }
                if (redirects >= MAX_REDIRECTS) {
                    context.logger()
                            .error("Exceeded HTTP redirect limit from " + safeTarget);
                    throw JobExecutionException.nonRetryable(
                            "HTTP redirect limit of " + MAX_REDIRECTS + " exceeded");
                }
                URI nextUri;
                try {
                    nextUri = currentUri.resolve(location.trim());
                } catch (IllegalArgumentException exception) {
                    throw JobExecutionException.nonRetryable(
                            "HTTP redirect Location is not a valid URL", exception);
                }
                target = validateTarget(nextUri);
                redirects++;
                if (!sameHost(currentUri, nextUri)) {
                    headers = withoutAuthorization(headers);
                }
                context.logger()
                        .info(
                                "Following HTTP "
                                        + status
                                        + " redirect ("
                                        + redirects
                                        + "/"
                                        + MAX_REDIRECTS
                                        + ") to "
                                        + safeTarget(nextUri));
                currentUri = nextUri;
                continue;
            }
            if (status < 200 || status >= 300) {
                context.logger().error("Received HTTP " + status + " from " + safeTarget);
                boolean retryable = status == 429 || status >= 500;
                throw new JobExecutionException(
                        "HTTP request failed with status " + status + " for " + safeTarget,
                        null,
                        retryable);
            }
            context.logger().info("Received HTTP " + status + " from " + safeTarget);
            return new JobExecutionResult(
                    "HTTP " + status, new String(response.body(), StandardCharsets.UTF_8));
        }
    }

    private ValidatedHttpTarget validateTarget(URI uri) throws JobExecutionException {
        try {
            return allowListPolicy.validate(uri);
        } catch (HttpTargetDeniedException exception) {
            throw JobExecutionException.nonRetryable(exception.getMessage(), exception);
        }
    }

    private static Duration remainingTimeout(Duration timeout, long deadlineNanos)
            throws JobExecutionException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new JobExecutionException(
                    "HTTP request timed out after " + timeout.toSeconds() + "s", null, true);
        }
        return Duration.ofNanos(remainingNanos);
    }

    private static long deadlineNanos(Duration timeout) {
        long now = System.nanoTime();
        long duration = timeout.toNanos();
        long deadline = now + duration;
        return deadline < now ? Long.MAX_VALUE : deadline;
    }

    private static Map<String, String> withoutAuthorization(Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!"authorization".equalsIgnoreCase(entry.getKey())
                    && !"proxy-authorization".equalsIgnoreCase(entry.getKey())) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static boolean sameHost(URI first, URI second) {
        return normalizeHost(first.getHost()).equals(normalizeHost(second.getHost()));
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private static Map<String, String> outboundHeaders(JobExecutionContext context)
            throws JobExecutionException {
        Object rawHeaders = context.params().get("headers");
        Map<String, String> result = new LinkedHashMap<>();
        if (rawHeaders != null) {
            if (!(rawHeaders instanceof Map<?, ?> headers)) {
                throw JobExecutionException.nonRetryable("params.headers must be an object");
            }
            for (Map.Entry<?, ?> entry : headers.entrySet()) {
                if (!(entry.getKey() instanceof String name)
                        || !(entry.getValue() instanceof String value)) {
                    throw JobExecutionException.nonRetryable(
                            "params.headers must contain string values");
                }
                if (!isManagedHeader(name)) {
                    result.put(name, value);
                }
            }
        }
        result.put("Idempotency-Key", context.runId().toString());
        result.put("X-TaskForge-Job-Id", context.jobId().toString());
        result.put("X-TaskForge-Attempt-No", Integer.toString(context.attemptNo()));
        return result;
    }

    private static boolean isManagedHeader(String name) {
        return "idempotency-key".equalsIgnoreCase(name)
                || "x-taskforge-job-id".equalsIgnoreCase(name)
                || "x-taskforge-attempt-no".equalsIgnoreCase(name);
    }

    private static URI parseUri(Object rawUrl) throws JobExecutionException {
        if (!(rawUrl instanceof String url) || url.isBlank()) {
            throw JobExecutionException.nonRetryable("params.url is required");
        }
        try {
            return URI.create(url.trim());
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
}
