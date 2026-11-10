package com.taskforge.core.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.model.JobType;
import com.taskforge.core.model.ScheduleKind;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JobConfigurationValidatorTest {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    private final JobConfigurationValidator validator =
            new JobConfigurationValidator(
                    new HttpAllowListPolicy(
                            List.of("api.example.com"),
                            false,
                            host -> List.of(InetAddress.getByName("93.184.216.34"))));

    @Test
    void validatesAllJobTypesAndScheduleKinds() {
        ValidatedJobConfiguration http =
                validator.validate(
                        JobType.HTTP,
                        Map.of(
                                "url",
                                "https://api.example.com/hook",
                                "method",
                                "POST",
                                "headers",
                                Map.of("Content-Type", "application/json")),
                        ScheduleKind.MANUAL,
                        null,
                        null,
                        "UTC",
                        NOW,
                        true);
        assertNull(http.nextRunAt());

        ValidatedJobConfiguration email =
                validator.validate(
                        JobType.EMAIL,
                        Map.of("to", "alice@example.com", "subject", "Hello", "body", "Body"),
                        ScheduleKind.ONCE,
                        null,
                        NOW.plusSeconds(3600),
                        "UTC",
                        NOW,
                        true);
        assertEquals(NOW.plusSeconds(3600), email.nextRunAt());

        ValidatedJobConfiguration report =
                validator.validate(
                        JobType.REPORT,
                        Map.of("reportName", "jobs-summary"),
                        ScheduleKind.CRON,
                        "0 30 2 * * *",
                        null,
                        "America/New_York",
                        NOW,
                        true);
        assertEquals(Instant.parse("2026-12-22T07:30:00Z"), report.nextRunAt());
    }

    @Test
    void rejectsInvalidCronZoneOnceAndJobParameters() {
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.REPORT,
                                Map.of("reportName", "summary"),
                                ScheduleKind.CRON,
                                "not a cron",
                                null,
                                "UTC",
                                NOW,
                                true),
                "cronExpression");
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.REPORT,
                                Map.of("reportName", "summary"),
                                ScheduleKind.CRON,
                                "0 0 * * * *",
                                null,
                                "Mars/Olympus",
                                NOW,
                                true),
                "timeZone");
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.REPORT,
                                Map.of("reportName", "summary"),
                                ScheduleKind.ONCE,
                                null,
                                NOW.minusSeconds(1),
                                "UTC",
                                NOW,
                                true),
                "oneTimeAt");
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.HTTP,
                                Map.of("url", "https://evil.example/hook"),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                NOW,
                                true),
                "params.url");
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.EMAIL,
                                Map.of("subject", "Hello", "body", "Body"),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                NOW,
                                true),
                "params.to");
        assertFieldError(
                () ->
                        validator.validate(
                                JobType.REPORT,
                                Map.of(),
                                ScheduleKind.MANUAL,
                                null,
                                null,
                                "UTC",
                                NOW,
                                true),
                "params.reportName");
    }

    private static void assertFieldError(Runnable action, String field) {
        JobValidationException exception = assertThrows(JobValidationException.class, action::run);
        assertTrue(
                exception.getFieldErrors().containsKey(field),
                exception.getFieldErrors().toString());
    }
}
