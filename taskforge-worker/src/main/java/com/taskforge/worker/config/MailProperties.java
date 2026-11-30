package com.taskforge.worker.config;

import com.taskforge.core.validation.EmailLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "taskforge.mail")
public record MailProperties(
        String host,
        Integer port,
        SmtpTlsMode tlsMode,
        String username,
        String password,
        String from,
        Integer connectionTimeoutMs,
        Integer readTimeoutMs,
        Integer writeTimeoutMs,
        Integer maxRecipients,
        Integer maxBodyBytes) {

    public MailProperties {
        if (host == null || host.isBlank()) {
            host = "localhost";
        }
        if (port == null) {
            port = 1025;
        }
        if (tlsMode == null) {
            tlsMode = SmtpTlsMode.NONE;
        }
        if (username == null) {
            username = "";
        }
        if (password == null) {
            password = "";
        }
        if (from == null || from.isBlank()) {
            from = "taskforge@localhost";
        }
        if (connectionTimeoutMs == null) {
            connectionTimeoutMs = 5000;
        }
        if (readTimeoutMs == null) {
            readTimeoutMs = 5000;
        }
        if (writeTimeoutMs == null) {
            writeTimeoutMs = 5000;
        }
        if (maxRecipients == null) {
            maxRecipients = EmailLimits.MAX_RECIPIENTS;
        }
        if (maxBodyBytes == null) {
            maxBodyBytes = EmailLimits.MAX_BODY_BYTES;
        }
        if (!username.isBlank() && tlsMode == SmtpTlsMode.NONE) {
            throw new IllegalArgumentException(
                    "SMTP credentials require TLS: set TASKFORGE_SMTP_TLS_MODE to STARTTLS or SSL");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("taskforge.mail.port must be between 1 and 65535");
        }
        if (connectionTimeoutMs < 1 || readTimeoutMs < 1 || writeTimeoutMs < 1) {
            throw new IllegalArgumentException("taskforge.mail timeouts must be positive");
        }
        if (maxRecipients < 1 || maxRecipients > EmailLimits.MAX_RECIPIENTS) {
            throw new IllegalArgumentException(
                    "taskforge.mail.max-recipients must be between 1 and "
                            + EmailLimits.MAX_RECIPIENTS);
        }
        if (maxBodyBytes < 1 || maxBodyBytes > 1024 * 1024) {
            throw new IllegalArgumentException(
                    "taskforge.mail.max-body-bytes must be between 1 and 1048576");
        }
    }

    @Override
    public String toString() {
        return "MailProperties["
                + "host=" + host
                + ", port=" + port
                + ", tlsMode=" + tlsMode
                + ", username=<redacted>"
                + ", password=<redacted>"
                + ", from=" + from
                + ", connectionTimeoutMs=" + connectionTimeoutMs
                + ", readTimeoutMs=" + readTimeoutMs
                + ", writeTimeoutMs=" + writeTimeoutMs
                + ", maxRecipients=" + maxRecipients
                + ", maxBodyBytes=" + maxBodyBytes
                + ']';
    }
}
