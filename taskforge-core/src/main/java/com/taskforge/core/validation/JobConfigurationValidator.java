package com.taskforge.core.validation;

import com.taskforge.core.model.JobType;
import com.taskforge.core.model.ScheduleKind;
import com.taskforge.core.scheduling.CronNextRunCalculator;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.scheduling.support.CronExpression;

public final class JobConfigurationValidator {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern HEADER_NAME_PATTERN =
            Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]+$");
    private static final Set<String> HTTP_METHODS =
            Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final HttpAllowListPolicy allowListPolicy;

    public JobConfigurationValidator(HttpAllowListPolicy allowListPolicy) {
        this.allowListPolicy = allowListPolicy;
    }

    public ValidatedJobConfiguration validate(
            JobType jobType,
            Map<String, Object> params,
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            Instant now,
            boolean requireFutureOnce) {
        Map<String, String> errors = new LinkedHashMap<>();
        String normalizedCron = trimToNull(cronExpression);
        String normalizedZone = trimToNull(timeZone);

        if (jobType == null) {
            errors.put("jobType", "Job type is required");
        } else if (params == null) {
            errors.put("params", "Parameters are required");
        } else {
            validateParams(jobType, params, errors);
        }

        ZoneId zone = validateZone(normalizedZone, errors);
        Instant nextRunAt =
                validateSchedule(
                        scheduleKind,
                        normalizedCron,
                        oneTimeAt,
                        zone,
                        now,
                        requireFutureOnce,
                        errors);

        if (!errors.isEmpty()) {
            throw new JobValidationException(errors);
        }
        return new ValidatedJobConfiguration(
                jobType,
                params,
                scheduleKind,
                normalizedCron,
                oneTimeAt,
                normalizedZone,
                nextRunAt);
    }

    private void validateParams(
            JobType jobType, Map<String, Object> params, Map<String, String> errors) {
        switch (jobType) {
            case HTTP -> validateHttp(params, errors);
            case EMAIL -> validateEmail(params, errors);
            case REPORT -> validateReport(params, errors);
        }
    }

    private void validateHttp(Map<String, Object> params, Map<String, String> errors) {
        String url = requiredString(params, "url", "params.url", 2048, errors);
        if (url != null) {
            try {
                URI uri = new URI(url);
                String scheme = uri.getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                    errors.put("params.url", "URL must use http or https");
                } else if (uri.getHost() == null || uri.getUserInfo() != null) {
                    errors.put("params.url", "URL must contain a host and no user info");
                } else if (!allowListPolicy.isAllowed(uri)) {
                    errors.put("params.url", "URL host is not in the allow-list");
                }
            } catch (URISyntaxException exception) {
                errors.put("params.url", "URL is not valid");
            }
        }

        if (params.containsKey("method")) {
            Object methodValue = params.get("method");
            if (!(methodValue instanceof String method)
                    || !HTTP_METHODS.contains(method.toUpperCase(Locale.ROOT))) {
                errors.put("params.method", "HTTP method is not supported");
            }
        }

        if (params.containsKey("headers")) {
            Object headersValue = params.get("headers");
            if (!(headersValue instanceof Map<?, ?> headers)) {
                errors.put("params.headers", "Headers must be an object");
            } else {
                for (Map.Entry<?, ?> entry : headers.entrySet()) {
                    String name = String.valueOf(entry.getKey());
                    if (!HEADER_NAME_PATTERN.matcher(name).matches()) {
                        errors.put("params.headers." + name, "Header name is not valid");
                        continue;
                    }
                    if (!(entry.getValue() instanceof String headerValue)
                            || headerValue.contains("\r")
                            || headerValue.contains("\n")) {
                        errors.put("params.headers." + name, "Header value is not valid");
                    }
                }
            }
        }

        if (params.containsKey("body") && !(params.get("body") instanceof String)) {
            errors.put("params.body", "Body must be a string");
        }
    }

    private void validateEmail(Map<String, Object> params, Map<String, String> errors) {
        String to = requiredString(params, "to", "params.to", 254, errors);
        if (to != null && !EMAIL_PATTERN.matcher(to).matches()) {
            errors.put("params.to", "Recipient email is not valid");
        }
        requiredString(params, "subject", "params.subject", 200, errors);
        requiredString(params, "body", "params.body", 100_000, errors);
    }

    private void validateReport(Map<String, Object> params, Map<String, String> errors) {
        requiredString(params, "reportName", "params.reportName", 100, errors);
        if (params.containsKey("filters") && !(params.get("filters") instanceof Map<?, ?>)) {
            errors.put("params.filters", "Filters must be an object");
        }
    }

    private ZoneId validateZone(String timeZone, Map<String, String> errors) {
        if (timeZone == null) {
            errors.put("timeZone", "Time zone is required");
            return null;
        }
        if (!ZoneId.getAvailableZoneIds().contains(timeZone)) {
            errors.put("timeZone", "Time zone must be a valid IANA zone ID");
            return null;
        }
        return ZoneId.of(timeZone);
    }

    private Instant validateSchedule(
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            ZoneId zone,
            Instant now,
            boolean requireFutureOnce,
            Map<String, String> errors) {
        if (scheduleKind == null) {
            errors.put("scheduleKind", "Schedule kind is required");
            return null;
        }
        return switch (scheduleKind) {
            case MANUAL -> {
                if (cronExpression != null) {
                    errors.put("cronExpression", "MANUAL jobs cannot define a cron expression");
                }
                if (oneTimeAt != null) {
                    errors.put("oneTimeAt", "MANUAL jobs cannot define a one-time timestamp");
                }
                yield null;
            }
            case ONCE -> {
                if (cronExpression != null) {
                    errors.put("cronExpression", "ONCE jobs cannot define a cron expression");
                }
                if (oneTimeAt == null) {
                    errors.put("oneTimeAt", "ONCE jobs require a one-time timestamp");
                } else if (requireFutureOnce && !oneTimeAt.isAfter(now)) {
                    errors.put("oneTimeAt", "One-time timestamp must be in the future");
                }
                yield oneTimeAt;
            }
            case CRON -> {
                if (oneTimeAt != null) {
                    errors.put("oneTimeAt", "CRON jobs cannot define a one-time timestamp");
                }
                if (cronExpression == null) {
                    errors.put("cronExpression", "CRON jobs require a cron expression");
                    yield null;
                }
                try {
                    CronExpression.parse(cronExpression);
                    if (zone == null) {
                        yield null;
                    }
                    Instant next =
                            CronNextRunCalculator.nextCronAfter(
                                    cronExpression, zone.getId(), now);
                    if (next == null) {
                        errors.put("cronExpression", "Cron expression has no future occurrence");
                        yield null;
                    }
                    yield next;
                } catch (IllegalArgumentException exception) {
                    errors.put("cronExpression", "Cron expression is not valid");
                    yield null;
                }
            }
        };
    }

    private static String requiredString(
            Map<String, Object> params,
            String key,
            String field,
            int maxLength,
            Map<String, String> errors) {
        Object value = params.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            errors.put(field, key + " is required");
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.length() > maxLength) {
            errors.put(field, key + " must be at most " + maxLength + " characters");
            return null;
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
