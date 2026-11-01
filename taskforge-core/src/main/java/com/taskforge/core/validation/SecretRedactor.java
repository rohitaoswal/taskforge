package com.taskforge.core.validation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class SecretRedactor {

    public static final String REDACTED = "[REDACTED]";
    private static final Set<String> SENSITIVE_FRAGMENTS =
            Set.of(
                    "password",
                    "passwd",
                    "secret",
                    "token",
                    "authorization",
                    "api_key",
                    "apikey",
                    "api-key",
                    "cookie",
                    "credential",
                    "private_key",
                    "private-key");

    public Map<String, Object> redact(Map<String, Object> value) {
        if (value == null) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> redacted = (Map<String, Object>) redactValue(value);
        return redacted;
    }

    public Map<String, Object> restoreRedacted(
            Map<String, Object> incoming, Map<String, Object> existing) {
        if (incoming == null) {
            return Map.of();
        }
        Map<String, Object> safeExisting = existing == null ? Map.of() : existing;
        @SuppressWarnings("unchecked")
        Map<String, Object> restored = (Map<String, Object>) restoreValue(incoming, safeExisting);
        return restored;
    }

    public boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return SENSITIVE_FRAGMENTS.stream().anyMatch(lower::contains);
    }

    private Object redactValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                result.put(key, isSensitiveKey(key) ? REDACTED : redactValue(entry.getValue()));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(redactValue(item));
            }
            return result;
        }
        return value;
    }

    private Object restoreValue(Object incoming, Object existing) {
        if (incoming instanceof Map<?, ?> incomingMap) {
            Map<?, ?> existingMap = existing instanceof Map<?, ?> map ? map : Map.of();
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : incomingMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (isSensitiveKey(key)
                        && REDACTED.equals(value)
                        && existingMap.containsKey(entry.getKey())) {
                    result.put(key, existingMap.get(entry.getKey()));
                } else if (value instanceof Map<?, ?> && existingMap.containsKey(entry.getKey())) {
                    result.put(key, restoreValue(value, existingMap.get(entry.getKey())));
                } else {
                    result.put(key, value);
                }
            }
            return result;
        }
        if (incoming instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return incoming;
    }
}
