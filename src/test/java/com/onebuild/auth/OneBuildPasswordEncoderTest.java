package com.onebuild.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OneBuildPasswordEncoderTest {

    private final OneBuildPasswordEncoder encoder = new OneBuildPasswordEncoder();

    @Test
    void encodesWithBcryptAndNoPlaintext() {
        String first = encoder.encode("secretPass1");
        String second = encoder.encode("secretPass1");

        assertTrue(first.startsWith("$2"), first);
        assertEquals(60, first.length(), first);
        assertFalse(first.contains("secretPass1"));
        assertNotEquals(first, second, "bcrypt 应带随机盐");
        assertTrue(encoder.matches("secretPass1", first));
        assertTrue(encoder.matches("secretPass1", second));
        assertFalse(encoder.matches("secretPass2", first));
    }

    @Test
    void verifiesLegacyMd5SaltHash() {
        String legacy = new Md5SaltPasswordEncoder().encode("legacyPass1");
        assertTrue(legacy.startsWith("md5$"));
        assertTrue(encoder.matches("legacyPass1", legacy));
        assertFalse(encoder.matches("wrong", legacy));
        assertFalse(encoder.matches("legacyPass1", "md5$bad"));
        assertFalse(encoder.matches("legacyPass1", "md5$$"));
    }

    @Test
    void rejectsMalformedAndNullInputsSafely() {
        assertFalse(encoder.matches("secretPass1", "plain-text-password"));
        assertFalse(encoder.matches("secretPass1", "$2invalid"));
        assertFalse(encoder.matches("secretPass1", ""));
        assertFalse(encoder.matches(null, encoder.encode("secretPass1")));
        assertFalse(encoder.matches("secretPass1", null));
        assertThrows(IllegalArgumentException.class, () -> encoder.encode(null));
        assertDoesNotThrow(() -> encoder.matches("a", "md5$" + "a".repeat(32) + "$" + "b".repeat(32)));
    }
}
