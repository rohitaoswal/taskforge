package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.model.JobType;
import com.taskforge.worker.config.MailProperties;
import com.taskforge.worker.config.SmtpTlsMode;
import com.taskforge.worker.execution.BufferedJobLogger;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;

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

    @Test
    void mapsTlsModesToJakartaMailSettings() {
        Properties none = EmailJobHandler.mailSettings(properties(SmtpTlsMode.NONE, "", ""), 30);
        assertEquals("false", none.getProperty("mail.smtp.starttls.enable"));
        assertEquals("false", none.getProperty("mail.smtp.ssl.enable"));
        assertEquals("false", none.getProperty("mail.smtp.auth"));

        Properties starttls =
                EmailJobHandler.mailSettings(
                        properties(SmtpTlsMode.STARTTLS, "smtp-user", "smtp-pass"), 30);
        assertEquals("true", starttls.getProperty("mail.smtp.starttls.enable"));
        assertEquals("true", starttls.getProperty("mail.smtp.starttls.required"));
        assertEquals("true", starttls.getProperty("mail.smtp.ssl.checkserveridentity"));
        assertEquals("true", starttls.getProperty("mail.smtp.auth"));
        assertNull(starttls.getProperty("mail.smtp.ssl.enable"));

        Properties ssl =
                EmailJobHandler.mailSettings(
                        properties(SmtpTlsMode.SSL, "smtp-user", "smtp-pass"), 30);
        assertEquals("true", ssl.getProperty("mail.smtp.ssl.enable"));
        assertEquals("true", ssl.getProperty("mail.smtp.ssl.checkserveridentity"));
        assertEquals("true", ssl.getProperty("mail.smtp.auth"));
        assertNull(ssl.getProperty("mail.smtp.starttls.enable"));
    }

    @Test
    void capsSmtpTimeoutsByTheJobTimeout() {
        MailProperties properties =
                new MailProperties(
                        "127.0.0.1",
                        1025,
                        SmtpTlsMode.NONE,
                        "",
                        "",
                        "taskforge@example.com",
                        5000,
                        7000,
                        9000,
                        10,
                        100_000);

        Properties settings = EmailJobHandler.mailSettings(properties, 2);

        assertEquals("2000", settings.getProperty("mail.smtp.connectiontimeout"));
        assertEquals("2000", settings.getProperty("mail.smtp.timeout"));
        assertEquals("2000", settings.getProperty("mail.smtp.writetimeout"));
    }

    @Test
    void classifiesAuthenticationFailureAsNonRetryableWithPlainMessage() {
        JobExecutionException exception =
                EmailJobHandler.classifySendFailure(
                        new MailAuthenticationException(
                                "535 smtp-user-secret smtp-password-secret rejected"));

        assertFalse(exception.isRetryable());
        assertEquals(
                "SMTP authentication failed, check the username and app password",
                exception.getMessage());
        assertNull(exception.getCause());
    }

    @Test
    void classifiesInvalidRecipientAsNonRetryable() throws Exception {
        SendFailedException sendFailed =
                new SendFailedException(
                        "550 5.1.1 Invalid Addresses",
                        null,
                        new jakarta.mail.Address[] {new InternetAddress("nobody@example.com")},
                        null,
                        null);

        JobExecutionException exception =
                EmailJobHandler.classifySendFailure(
                        new MailSendException("Invalid Addresses", sendFailed));

        assertFalse(exception.isRetryable());
        assertEquals("SMTP recipient address was rejected", exception.getMessage());
    }

    @Test
    void classifiesConnectionAndTimeoutFailuresAsRetryable() {
        JobExecutionException timeout =
                EmailJobHandler.classifySendFailure(
                        new MailSendException(
                                "read timed out", new SocketTimeoutException("Read timed out")));
        assertTrue(timeout.isRetryable());
        assertTrue(timeout.getMessage().contains("timed out"), timeout.getMessage());

        JobExecutionException connection =
                EmailJobHandler.classifySendFailure(
                        new MailSendException(
                                "connect failed", new ConnectException("Connection refused")));
        assertTrue(connection.isRetryable());
        assertTrue(connection.getMessage().contains("connection"), connection.getMessage());
    }

    @Test
    void classifiesPreparationFailureAsNonRetryable() {
        JobExecutionException exception =
                EmailJobHandler.classifySendFailure(
                        new MailPreparationException("bad message"));

        assertFalse(exception.isRetryable());
        assertEquals("SMTP message preparation failed", exception.getMessage());
    }

    @Test
    void smtpConnectionFailureNeverLeaksCredentialsInLogsOrException() {
        String username = "smtp-user-secret";
        String password = "smtp-password-secret";
        EmailJobHandler credentialHandler =
                new EmailJobHandler(
                        new MailProperties(
                                "127.0.0.1",
                                1,
                                SmtpTlsMode.STARTTLS,
                                username,
                                password,
                                "taskforge@example.com",
                                500,
                                500,
                                500,
                                10,
                                100_000));
        BufferedJobLogger logger = new BufferedJobLogger(Clock.systemUTC());
        JobExecutionContext context =
                new JobExecutionContext(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        1,
                        JobType.EMAIL,
                        mapOf("to", "alice@example.com", "subject", "Hi", "body", "Body"),
                        5,
                        logger);

        JobExecutionException exception =
                assertThrows(JobExecutionException.class, () -> credentialHandler.execute(context));

        assertTrue(exception.isRetryable());
        assertNull(exception.getCause());
        assertFalse(exception.getMessage().contains(username));
        assertFalse(exception.getMessage().contains(password));
        String logs =
                logger.snapshot().stream()
                        .map(entry -> entry.message())
                        .collect(Collectors.joining("\n"));
        assertFalse(logs.contains(username));
        assertFalse(logs.contains(password));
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
        return properties(SmtpTlsMode.NONE, "", "");
    }

    private static MailProperties properties(
            SmtpTlsMode tlsMode, String username, String password) {
        return new MailProperties(
                "127.0.0.1",
                1,
                tlsMode,
                username,
                password,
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
