package com.taskforge.api.auth.service;

import com.taskforge.api.config.AuthenticatedUser;
import com.taskforge.api.config.JwtProperties;
import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Role;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class JwtService {

    private static final String ISSUER = "taskforge";
    private static final String ALGORITHM = "HS256";
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Base64.Encoder BASE64_ENCODER =
            Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_DECODER = Base64.getUrlDecoder();
    private static final byte[] HEADER_BYTES =
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8);

    private final byte[] secret;
    private final long expirySeconds;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public JwtService(JwtProperties properties, Clock clock, ObjectMapper objectMapper) {
        this.secret = properties.secret().getBytes(StandardCharsets.UTF_8);
        this.expirySeconds = properties.expirySeconds();
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    public IssuedToken issue(AppUser user) {
        Instant issuedAt = clock.instant();
        Instant expiresAt = issuedAt.plusSeconds(expirySeconds);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", ISSUER);
        payload.put("sub", user.getId().toString());
        payload.put("email", user.getUsername());
        payload.put("role", user.getRole().name());
        payload.put("iat", issuedAt.getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());
        String header = encode(HEADER_BYTES);
        String body = encode(writeJson(payload));
        String signingInput = header + "." + body;
        String signature = encode(sign(signingInput));
        return new IssuedToken(signingInput + "." + signature, issuedAt, expiresAt, expirySeconds);
    }

    public Optional<AuthenticatedUser> parse(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> header = readMap(decode(parts[0]));
            if (!ALGORITHM.equals(header.get("alg"))) {
                return Optional.empty();
            }
            byte[] suppliedSignature = decode(parts[2]);
            byte[] expectedSignature = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expectedSignature, suppliedSignature)) {
                return Optional.empty();
            }
            Map<String, Object> payload = readMap(decode(parts[1]));
            if (!ISSUER.equals(payload.get("iss"))) {
                return Optional.empty();
            }
            if (!(payload.get("exp") instanceof Number expiresAt)
                    || expiresAt.longValue() <= clock.instant().getEpochSecond()) {
                return Optional.empty();
            }
            UUID userId = UUID.fromString(String.valueOf(payload.get("sub")));
            String email = String.valueOf(payload.get("email"));
            Role role = Role.valueOf(String.valueOf(payload.get("role")));
            return Optional.of(new AuthenticatedUser(userId, email, role));
        } catch (IllegalArgumentException
                | JacksonException
                | NullPointerException exception) {
            return Optional.empty();
        }
    }

    private byte[] writeJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Could not serialize JWT payload", exception);
        }
    }

    private Map<String, Object> readMap(byte[] bytes) {
        Map<String, Object> parsed = objectMapper.readValue(bytes, MAP_TYPE);
        if (parsed == null) {
            throw new IllegalArgumentException("JWT segment was empty");
        }
        return parsed;
    }

    private byte[] sign(String signingInput) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, MAC_ALGORITHM));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException("HmacSHA256 is unavailable", exception);
        }
    }

    private static String encode(byte[] bytes) {
        return BASE64_ENCODER.encodeToString(bytes);
    }

    private static byte[] decode(String value) {
        return BASE64_DECODER.decode(value);
    }

    public record IssuedToken(
            String token, Instant issuedAt, Instant expiresAt, long expiresInSeconds) {
    }
}
