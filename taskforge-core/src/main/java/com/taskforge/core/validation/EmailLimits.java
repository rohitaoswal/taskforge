package com.taskforge.core.validation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

public final class EmailLimits {

    public static final int MAX_RECIPIENTS = 10;
    public static final int MAX_SUBJECT_LENGTH = 200;
    public static final int MAX_BODY_BYTES = 100_000;

    private static final Pattern ADDRESS =
            Pattern.compile(
                    "^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                            + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");

    private EmailLimits() {
    }

    public static List<String> parseRecipients(Object raw) {
        List<String> recipients = new ArrayList<>();
        if (raw instanceof String text) {
            if (containsHeaderBreak(text)) {
                throw new IllegalArgumentException("Recipient contains a line break");
            }
            for (String part : text.split("[,;]", -1)) {
                recipients.add(part.trim());
            }
        } else if (raw instanceof Collection<?> values) {
            for (Object value : values) {
                if (!(value instanceof String text)) {
                    throw new IllegalArgumentException("Recipient must be a string");
                }
                if (containsHeaderBreak(text)) {
                    throw new IllegalArgumentException("Recipient contains a line break");
                }
                recipients.add(text.trim());
            }
        } else {
            throw new IllegalArgumentException("Recipient must be a string or list of strings");
        }
        if (recipients.isEmpty() || recipients.size() > MAX_RECIPIENTS) {
            throw new IllegalArgumentException(
                    "Recipient count must be between 1 and " + MAX_RECIPIENTS);
        }
        for (String recipient : recipients) {
            if (recipient.isEmpty() || recipient.length() > 254 || !ADDRESS.matcher(recipient).matches()) {
                throw new IllegalArgumentException("Recipient email is not valid");
            }
        }
        return List.copyOf(recipients);
    }

    public static boolean validSubject(String subject) {
        return subject != null
                && !subject.isBlank()
                && subject.length() <= MAX_SUBJECT_LENGTH
                && !containsHeaderBreak(subject);
    }

    public static boolean validBody(String body) {
        return body != null
                && !body.isBlank()
                && body.getBytes(StandardCharsets.UTF_8).length <= MAX_BODY_BYTES;
    }

    public static boolean containsHeaderBreak(String value) {
        return value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0);
    }
}
