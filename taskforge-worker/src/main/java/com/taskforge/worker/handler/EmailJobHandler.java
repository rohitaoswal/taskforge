package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.execution.JobExecutionContext;
import com.taskforge.core.execution.JobExecutionResult;
import com.taskforge.core.execution.JobHandler;
import com.taskforge.core.model.JobType;
import com.taskforge.core.validation.EmailLimits;
import com.taskforge.worker.config.MailProperties;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

public final class EmailJobHandler implements JobHandler {

    private final MailProperties properties;

    public EmailJobHandler(MailProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public boolean supports(JobType jobType) {
        return jobType == JobType.EMAIL;
    }

    @Override
    public JobExecutionResult execute(JobExecutionContext context) throws JobExecutionException {
        List<String> recipients;
        try {
            Object rawRecipients = context.params().get("to");
            if (rawRecipients == null) {
                throw JobExecutionException.nonRetryable("EMAIL to is required");
            }
            recipients = EmailLimits.parseRecipients(rawRecipients);
        } catch (JobExecutionException exception) {
            throw exception;
        } catch (IllegalArgumentException exception) {
            throw JobExecutionException.nonRetryable(exception.getMessage(), exception);
        }
        if (recipients.size() > properties.maxRecipients()) {
            throw JobExecutionException.nonRetryable(
                    "EMAIL recipient count exceeds configured maximum "
                            + properties.maxRecipients());
        }
        String subject = stringParam(context, "subject");
        if (!EmailLimits.validSubject(subject)) {
            throw JobExecutionException.nonRetryable(
                    "EMAIL subject is missing, too long or contains a line break");
        }
        String body = stringParam(context, "body");
        if (!EmailLimits.validBody(body)
                || body.getBytes(StandardCharsets.UTF_8).length > properties.maxBodyBytes()) {
            throw JobExecutionException.nonRetryable(
                    "EMAIL body is missing or exceeds the configured size limit");
        }

        String from = properties.from().trim();
        if (EmailLimits.containsHeaderBreak(from)) {
            throw JobExecutionException.nonRetryable("Configured EMAIL sender is not valid");
        }
        try {
            InternetAddress parsedFrom = new InternetAddress(from, true);
            parsedFrom.validate();
        } catch (MessagingException exception) {
            throw JobExecutionException.nonRetryable(
                    "Configured EMAIL sender is not valid", exception);
        }

        JavaMailSenderImpl sender = createSender(context.timeoutSeconds());
        MimeMessage message = sender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(recipients.toArray(String[]::new));
            helper.setSubject(subject);
            helper.setText(body, false);
            message.setHeader(
                    "Message-ID", "<taskforge-" + context.runId() + "@" + senderDomain(from) + ">");
            message.setHeader("X-TaskForge-Run-Id", context.runId().toString());
        } catch (MessagingException exception) {
            throw JobExecutionException.nonRetryable(
                    "EMAIL message could not be prepared", exception);
        }

        context.logger().info("Sending EMAIL to " + recipients.size() + " recipient(s)");
        try {
            sender.send(message);
        } catch (MailException exception) {
            throw classifySendFailure(exception);
        }
        context.logger().info("EMAIL accepted by SMTP server");
        return new JobExecutionResult("Email accepted by SMTP server", null);
    }

    private JavaMailSenderImpl createSender(int timeoutSeconds) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(properties.host());
        sender.setPort(properties.port());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());
        if (!properties.username().isBlank()) {
            sender.setUsername(properties.username());
            sender.setPassword(properties.password());
        }
        sender.setJavaMailProperties(mailSettings(properties, timeoutSeconds));
        return sender;
    }

    static Properties mailSettings(MailProperties properties, int timeoutSeconds) {
        long jobTimeoutMillis = Math.max(1L, timeoutSeconds * 1000L);
        Properties mailProperties = new Properties();
        mailProperties.setProperty(
                "mail.smtp.connectiontimeout",
                Long.toString(Math.min(properties.connectionTimeoutMs(), jobTimeoutMillis)));
        mailProperties.setProperty(
                "mail.smtp.timeout",
                Long.toString(Math.min(properties.readTimeoutMs(), jobTimeoutMillis)));
        mailProperties.setProperty(
                "mail.smtp.writetimeout",
                Long.toString(Math.min(properties.writeTimeoutMs(), jobTimeoutMillis)));
        mailProperties.setProperty(
                "mail.smtp.auth", Boolean.toString(!properties.username().isBlank()));
        switch (properties.tlsMode()) {
            case NONE -> {
                mailProperties.setProperty("mail.smtp.starttls.enable", "false");
                mailProperties.setProperty("mail.smtp.ssl.enable", "false");
            }
            case STARTTLS -> {
                mailProperties.setProperty("mail.smtp.starttls.enable", "true");
                mailProperties.setProperty("mail.smtp.starttls.required", "true");
                mailProperties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            }
            case SSL -> {
                mailProperties.setProperty("mail.smtp.ssl.enable", "true");
                mailProperties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            }
        }
        return mailProperties;
    }

    static JobExecutionException classifySendFailure(Throwable exception) {
        if (isAuthenticationFailure(exception)) {
            return JobExecutionException.nonRetryable(
                    "SMTP authentication failed, check the username and app password");
        }
        if (isInvalidRecipient(exception)) {
            return JobExecutionException.nonRetryable("SMTP recipient address was rejected");
        }
        if (isPreparationFailure(exception)) {
            return JobExecutionException.nonRetryable("SMTP message preparation failed");
        }
        if (containsCause(exception, SocketTimeoutException.class)) {
            return new JobExecutionException(
                    "SMTP delivery timed out; the attempt will be retried", null, true);
        }
        if (isConnectionFailure(exception)) {
            return new JobExecutionException(
                    "SMTP connection failed; the attempt will be retried", null, true);
        }
        return new JobExecutionException(
                "SMTP delivery failed; the attempt will be retried", null, true);
    }

    private static boolean isAuthenticationFailure(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof MailAuthenticationException
                    || current instanceof AuthenticationFailedException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInvalidRecipient(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof SendFailedException sendFailed) {
                Address[] invalid = sendFailed.getInvalidAddresses();
                if (invalid != null && invalid.length > 0) {
                    return true;
                }
                String message = sendFailed.getMessage();
                if (message != null
                        && message.toLowerCase(Locale.ROOT).contains("invalid address")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPreparationFailure(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof MailPreparationException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConnectionFailure(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof SocketException
                    || current instanceof IOException
                    || "MailConnectException".equals(current.getClass().getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsCause(Throwable exception, Class<? extends Throwable> type) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private static String stringParam(JobExecutionContext context, String name)
            throws JobExecutionException {
        Object value = context.params().get(name);
        if (!(value instanceof String text)) {
            throw JobExecutionException.nonRetryable("EMAIL " + name + " is required");
        }
        return text;
    }

    private static String senderDomain(String from) {
        int at = from.lastIndexOf('@');
        String domain = at >= 0 ? from.substring(at + 1) : "taskforge.local";
        int end = domain.indexOf('>');
        if (end >= 0) {
            domain = domain.substring(0, end);
        }
        return domain.isBlank() ? "taskforge.local" : domain.trim();
    }
}
