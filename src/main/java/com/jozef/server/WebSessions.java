package com.jozef.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jozef.core.util.AtomicFiles;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Browser sessions that survive a restart. Only a SHA-256 of each session token is stored,
 * so the file alone does not let anyone in.
 */
@Slf4j
final class WebSessions {

    static final Duration LIFETIME = Duration.ofDays(30);
    private static final SecureRandom RANDOM = new SecureRandom();

    record Entry(String userId, long expiresAtMillis) {}

    private final Path file;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> sessions = new HashMap<>();

    WebSessions(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
        if (Files.exists(file)) {
            try {
                sessions.putAll(mapper.readValue(file.toFile(), new TypeReference<Map<String, Entry>>() {}));
            } catch (Exception e) {
                log.warn("Could not read {} — everyone has to sign in again: {}", file, e.getMessage());
            }
        }
    }

    /** Creates a session and returns its secret token (goes into the cookie). */
    synchronized String create(String userId) {
        long now = clock.millis();
        sessions.values().removeIf(e -> e.expiresAtMillis() <= now);
        String token = randomToken();
        sessions.put(sha256(token), new Entry(userId, now + LIFETIME.toMillis()));
        save();
        return token;
    }

    /** User id of a live session, or {@code null}. */
    synchronized String userOf(String token) {
        if (token == null || token.isBlank()) return null;
        Entry entry = sessions.get(sha256(token));
        return entry == null || entry.expiresAtMillis() <= clock.millis() ? null : entry.userId();
    }

    synchronized void end(String token) {
        if (token != null && sessions.remove(sha256(token)) != null) save();
    }

    private void save() {
        try {
            AtomicFiles.write(file, sessions, mapper);
        } catch (Exception e) {
            log.error("Could not save sessions to {}: {}", file, e.getMessage());
        }
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** SHA-256 as unpadded base64url (also the PKCE S256 challenge format). */
    static String sha256(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
