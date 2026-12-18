package com.onebuild.common;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretScrubberTest {

    @Test
    void replacesExactSecret() {
        String out = SecretScrubber.scrub("fatal: token abc123XYZ rejected", List.of("abc123XYZ"));
        assertFalse(out.contains("abc123XYZ"), out);
        assertTrue(out.contains("***"), out);
    }

    @Test
    void replacesLongestSecretFirst() {
        String out = SecretScrubber.scrub("value = super-secret-value here",
                List.of("secret", "super-secret-value"));
        assertFalse(out.contains("super-secret-value"), out);
        assertFalse(out.contains("secret "), out);
        assertTrue(out.contains("***"), out);
    }

    @Test
    void masksTokenPasswordAndAuthorizationPatterns() {
        String out = SecretScrubber.scrub(
                "Authorization: Bearer xyz123 token=abc password=pwd456", List.of());
        assertFalse(out.contains("xyz123"), out);
        assertFalse(out.contains("abc"), out);
        assertFalse(out.contains("pwd456"), out);
        assertTrue(out.contains("***"), out);
    }

    @Test
    void masksPrivateKeyBlockAndUrlCredentials() {
        String key = "-----BEGIN RSA PRIVATE KEY-----\nAAAAB3NzaC1\n-----END RSA PRIVATE KEY-----";
        String out = SecretScrubber.scrub("key " + key + " url http://user:pass@host/repo", List.of());
        assertFalse(out.contains("AAAAB3NzaC1"), out);
        assertFalse(out.contains("user:pass@"), out);
        assertTrue(out.contains("***PRIVATE_KEY***"), out);
    }

    @Test
    void truncatesLongOutputAndHandlesNull() {
        assertNull(SecretScrubber.scrub(null, List.of("x")));
        String out = SecretScrubber.scrub("a".repeat(900), List.of());
        assertEquals(500, out.length());
        assertEquals("***", SecretScrubber.scrub("secret", java.util.List.of("secret")).strip());
    }
}
