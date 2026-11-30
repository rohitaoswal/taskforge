package com.taskforge.worker.tools;

import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.model.JobType;
import com.taskforge.worker.config.MailProperties;
import com.taskforge.worker.config.SmtpTlsMode;
import com.taskforge.worker.execution.BufferedJobLogger;
import com.taskforge.worker.handler.EmailJobHandler;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class SendTestEmail {

    private SendTestEmail() {
    }

    public static void main(String[] args) {
        if (args.length < 1 || args[0].isBlank()) {
            System.out.println(
                    "FAILED: recipient is required (pass -PemailTo=you@example.com)");
            return;
        }
        String recipient = args[0].trim();
        MailProperties properties;
        try {
            properties = fromEnvironment();
        } catch (IllegalArgumentException exception) {
            System.out.println("FAILED: " + exception.getMessage());
            return;
        }
        System.out.println(
                "Configuration: host="
                        + properties.host()
                        + " port="
                        + properties.port()
                        + " tlsMode="
                        + properties.tlsMode()
                        + " from="
                        + properties.from());
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("to", recipient);
        params.put("subject", "TaskForge test email");
        params.put("body", "This is a test email sent by TaskForge's EMAIL handler.");
        JobExecutionContext context =
                new JobExecutionContext(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        1,
                        JobType.EMAIL,
                        params,
                        30,
                        new BufferedJobLogger(Clock.systemUTC()));
        try {
            JobExecutionResult result = new EmailJobHandler(properties).execute(context);
            System.out.println("SUCCESS: " + result.summary());
        } catch (JobExecutionException exception) {
            System.out.println(
                    "FAILED ("
                            + (exception.isRetryable() ? "retryable" : "non-retryable")
                            + "): "
                            + exception.getMessage());
        } catch (Exception exception) {
            System.out.println("FAILED (unexpected): " + exception.getClass().getSimpleName());
        }
    }

    static MailProperties fromEnvironment() {
        String password = System.getenv("TASKFORGE_SMTP_PASSWORD");
        if (password == null) {
            password = "";
        }
        return new MailProperties(
                env("TASKFORGE_SMTP_HOST", "localhost"),
                intEnv("TASKFORGE_SMTP_PORT", 1025),
                SmtpTlsMode.from(env("TASKFORGE_SMTP_TLS_MODE", "NONE")),
                env("TASKFORGE_SMTP_USERNAME", ""),
                password,
                env("TASKFORGE_MAIL_FROM", "taskforge@taskforge.local"),
                intEnv("TASKFORGE_SMTP_CONNECTION_TIMEOUT_MS", 5000),
                intEnv("TASKFORGE_SMTP_READ_TIMEOUT_MS", 5000),
                intEnv("TASKFORGE_SMTP_WRITE_TIMEOUT_MS", 5000),
                intEnv("TASKFORGE_MAIL_MAX_RECIPIENTS", 10),
                intEnv("TASKFORGE_MAIL_MAX_BODY_BYTES", 100000));
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static int intEnv(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(name + " must be a whole number");
        }
    }
}
