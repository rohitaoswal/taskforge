package com.taskforge.worker.config;

import java.util.Locale;

public enum SmtpTlsMode {
    NONE,
    STARTTLS,
    SSL;

    public static SmtpTlsMode from(String value) {
        if (value == null || value.isBlank()) {
            return NONE;
        }
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "NONE" -> NONE;
            case "STARTTLS" -> STARTTLS;
            case "SSL" -> SSL;
            default ->
                    throw new IllegalArgumentException(
                            "taskforge.mail.tls-mode must be one of NONE, STARTTLS or SSL");
        };
    }
}
