package com.taskforge.core.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecretRedactorTest {

    private final SecretRedactor redactor = new SecretRedactor();

    @Test
    void redactsSensitiveKeysAtEveryNestingLevel() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("Authorization", "Bearer secret-token");
        nested.put("Content-Type", "application/json");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("url", "https://api.example.com/hook");
        params.put("password", "plain-password");
        params.put("headers", nested);
        params.put("items", List.of(Map.of("apiKey", "key-123", "name", "visible")));

        Map<String, Object> redacted = redactor.redact(params);

        assertEquals("https://api.example.com/hook", redacted.get("url"));
        assertEquals(SecretRedactor.REDACTED, redacted.get("password"));
        @SuppressWarnings("unchecked")
        Map<String, Object> redactedHeaders = (Map<String, Object>) redacted.get("headers");
        assertEquals(SecretRedactor.REDACTED, redactedHeaders.get("Authorization"));
        assertEquals("application/json", redactedHeaders.get("Content-Type"));
        assertFalse(redacted.toString().contains("secret-token"));
        assertFalse(redacted.toString().contains("key-123"));
    }

    @Test
    void restoresRedactedSecretsFromExistingParameters() {
        Map<String, Object> existing =
                Map.of("headers", Map.of("Authorization", "Bearer original"));
        Map<String, Object> incoming =
                Map.of(
                        "headers",
                        Map.of(
                                "Authorization",
                                SecretRedactor.REDACTED,
                                "Content-Type",
                                "text/plain"));

        Map<String, Object> restored = redactor.restoreRedacted(incoming, existing);

        @SuppressWarnings("unchecked")
        Map<String, Object> headers = (Map<String, Object>) restored.get("headers");
        assertEquals("Bearer original", headers.get("Authorization"));
        assertEquals("text/plain", headers.get("Content-Type"));
        assertTrue(redactor.isSensitiveKey("client_secret"));
        assertFalse(redactor.isSensitiveKey("url"));
    }
}
