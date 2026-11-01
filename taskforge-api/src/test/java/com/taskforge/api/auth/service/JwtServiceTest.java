package com.taskforge.api.auth.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.api.config.AuthenticatedUser;
import com.taskforge.api.config.JwtProperties;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Role;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class JwtServiceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void issuesAndParsesATokenForTheUser() {
        JwtService jwtService =
                new JwtService(new JwtProperties(SECRET, 300), CLOCK, new ObjectMapper());
        UUID userId = UUID.randomUUID();
        AppUser user = new AppUser(userId, "alice@example.com", "hash", Role.USER, NOW);

        JwtService.IssuedToken issued = jwtService.issue(user);
        Optional<AuthenticatedUser> parsed = jwtService.parse(issued.token());

        assertTrue(parsed.isPresent());
        assertEquals(userId, parsed.orElseThrow().id());
        assertEquals("alice@example.com", parsed.orElseThrow().email());
        assertEquals(Role.USER, parsed.orElseThrow().role());
        assertEquals(NOW.plusSeconds(300), issued.expiresAt());
    }

    @Test
    void rejectsTamperedAndExpiredTokens() {
        JwtService jwtService =
                new JwtService(new JwtProperties(SECRET, 1), CLOCK, new ObjectMapper());
        AppUser user =
                new AppUser(UUID.randomUUID(), "alice@example.com", "hash", Role.USER, NOW);
        String token = jwtService.issue(user).token();

        assertFalse(jwtService.parse(token + "tampered").isPresent());

        Clock later = Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC);
        JwtService expiredService =
                new JwtService(new JwtProperties(SECRET, 1), later, new ObjectMapper());
        assertFalse(expiredService.parse(token).isPresent());
    }

    @Test
    void rejectsMissingShortSecretAndInvalidExpiry() {
        assertThrows(IllegalStateException.class, () -> new JwtProperties("", 300));
        assertThrows(IllegalStateException.class, () -> new JwtProperties("short", 300));
        assertThrows(IllegalStateException.class, () -> new JwtProperties(SECRET, 0));
    }
}
