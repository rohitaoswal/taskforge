package com.taskforge.core.validation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;

class HttpAllowListPolicyTest {

    private final HttpAllowListPolicy policy =
            new HttpAllowListPolicy(List.of("api.example.com", ".allowed.example.com"));

    @Test
    void allowsExactHostsAndExplicitSuffixesOnly() {
        assertTrue(policy.isAllowed(URI.create("https://api.example.com/hook")));
        assertTrue(policy.isAllowed(URI.create("http://jobs.allowed.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://other.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://evil-allowed.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("ftp://api.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://user@api.example.com/hook")));
    }
}
