package com.taskforge.worker.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MailPropertiesTest {

    @Test
    void toStringNeverExposesSmtpCredentials() {
        MailProperties properties =
                new MailProperties(
                        "smtp.example.com",
                        1025,
                        "smtp-user-secret",
                        "smtp-password-secret",
                        "taskforge@example.com",
                        5000,
                        5000,
                        5000,
                        10,
                        100_000);

        String rendered = properties.toString();

        assertTrue(rendered.contains("host=smtp.example.com"));
        assertFalse(rendered.contains("smtp-user-secret"));
        assertFalse(rendered.contains("smtp-password-secret"));
        assertTrue(rendered.contains("username=<redacted>"));
        assertTrue(rendered.contains("password=<redacted>"));
    }
}
