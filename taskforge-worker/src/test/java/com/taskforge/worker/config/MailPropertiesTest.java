package com.taskforge.worker.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MailPropertiesTest {

    @Test
    void toStringNeverExposesSmtpCredentials() {
        MailProperties properties =
                properties(SmtpTlsMode.STARTTLS, "smtp-user-secret", "smtp-password-secret");

        String rendered = properties.toString();

        assertTrue(rendered.contains("host=smtp.example.com"));
        assertTrue(rendered.contains("tlsMode=STARTTLS"));
        assertFalse(rendered.contains("smtp-user-secret"));
        assertFalse(rendered.contains("smtp-password-secret"));
        assertTrue(rendered.contains("username=<redacted>"));
        assertTrue(rendered.contains("password=<redacted>"));
    }

    @Test
    void rejectsCredentialsWithoutTlsWithoutLeakingThem() {
        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                properties(
                                        SmtpTlsMode.NONE,
                                        "smtp-user-secret",
                                        "smtp-password-secret"));

        assertTrue(exception.getMessage().contains("require TLS"), exception.getMessage());
        assertFalse(exception.getMessage().contains("smtp-user-secret"));
        assertFalse(exception.getMessage().contains("smtp-password-secret"));
    }

    @Test
    void allowsPlainModeWhenNoCredentialsAreConfigured() {
        MailProperties properties = properties(SmtpTlsMode.NONE, "", "");

        assertEquals(SmtpTlsMode.NONE, properties.tlsMode());
    }

    @Test
    void parsesTlsModeNamesCaseInsensitively() {
        assertEquals(SmtpTlsMode.NONE, SmtpTlsMode.from("none"));
        assertEquals(SmtpTlsMode.STARTTLS, SmtpTlsMode.from(" starttls "));
        assertEquals(SmtpTlsMode.SSL, SmtpTlsMode.from("SSL"));
        assertEquals(SmtpTlsMode.NONE, SmtpTlsMode.from(null));
        assertThrows(IllegalArgumentException.class, () -> SmtpTlsMode.from("bogus"));
    }

    private static MailProperties properties(SmtpTlsMode tlsMode, String username, String password) {
        return new MailProperties(
                "smtp.example.com",
                587,
                tlsMode,
                username,
                password,
                "taskforge@example.com",
                5000,
                5000,
                5000,
                10,
                100_000);
    }
}
