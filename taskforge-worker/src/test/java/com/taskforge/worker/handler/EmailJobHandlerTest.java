package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.model.JobType;
import com.taskforge.worker.config.MailProperties;
import com.taskforge.worker.execution.BufferedJobLogger;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EmailJobHandlerTest {

    private final EmailJobHandler handler = new EmailJobHandler(properties());

    @Test
    void rejectsHeaderInjectionInRecipientsAndSubject() {
        assertNonRetryable(
                mapOf("to", "alice@example.com\r\nBcc: victim@example.com", "subject", "Hi", "body", "Body"),
                "line break");
        assertNonRetryable(
                mapOf("to", "alice@example.com", "subject", "Hi\nBcc: victim@example.com", "body", "Body"),
                "line break");
    }

    @Test
    void rejectsOversizedBodyAndTooManyRecipients() {
        assertNonRetryable(
                mapOf(
                        "to", "alice@example.com",
                        "subject", "Hi",
                        "body", "x".repeat(100_001)),
                "size limit");
        String recipients =
                String.join(
                        ",",
                        java.util.stream.IntStream.rangeClosed(1, 11)
                                .mapToObj(index -> "user" + index + "@example.com")
                                .toList());
        assertNonRetryable(
                mapOf("to", recipients, "subject", "Hi", "body", "Body"), "between 1 and 10");
    }

    @Test
    void rejectsInvalidRecipientAddress() {
        assertNonRetryable(
                mapOf("to", "not-an-email", "subject", "Hi", "body", "Body"),
                "not valid");
    }

    private void assertNonRetryable(Map<String, Object> params, String messagePart) {
        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class,
                        () -> handler.execute(context(params)));
        assertFalse(exception.isRetryable());
        assertTrue(exception.getMessage().contains(messagePart), exception.getMessage());
    }

    private static JobExecutionContext context(Map<String, Object> params) {
        return new JobExecutionContext(
                UUID.randomUUID(),
                UUID.randomUUID(),
                1,
                JobType.EMAIL,
                params,
                10,
                new BufferedJobLogger(Clock.systemUTC()));
    }

    private static MailProperties properties() {
        return new MailProperties(
                "127.0.0.1",
                1,
                "",
                "",
                "taskforge@example.com",
                1000,
                1000,
                1000,
                10,
                100_000);
    }

    private static Map<String, Object> mapOf(String... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put(pairs[index], pairs[index + 1]);
        }
        return result;
    }
}
