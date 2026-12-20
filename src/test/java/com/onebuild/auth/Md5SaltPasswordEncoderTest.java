package com.onebuild.auth;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Md5SaltPasswordEncoderTest {

    private final Md5SaltPasswordEncoder encoder = new Md5SaltPasswordEncoder();

    @Test
    void encodesMd5WithRandomSaltAndNoPlaintext() {
        String first = encoder.encode("secretPass1");
        String second = encoder.encode("secretPass1");

        assertTrue(first.startsWith("md5$"), first);
        assertTrue(first.matches("md5\\$[0-9a-f]{32}\\$[0-9a-f]{32}"), first);
        assertFalse(first.contains("secretPass1"));
        assertNotEquals(first, second, "每次编码应使用随机盐");
        assertTrue(encoder.matches("secretPass1", first));
        assertTrue(encoder.matches("secretPass1", second));
    }

    @Test
    void rejectsWrongPasswordAndMalformedHash() {
        String encoded = encoder.encode("secretPass1");
        assertFalse(encoder.matches("secretPass2", encoded));
        assertFalse(encoder.matches("secretPass1", "md5$bad"));
        assertFalse(encoder.matches("secretPass1", "plain-text-password"));
        assertFalse(encoder.matches(null, encoded));
        assertFalse(encoder.matches("secretPass1", null));
    }

    @Test
    void stillVerifiesLegacyBcryptRowsWithoutEncodingThem() {
        String legacy = new BCryptPasswordEncoder().encode("admin123");
        assertTrue(encoder.matches("admin123", legacy));
        assertFalse(encoder.matches("wrong", legacy));
        assertTrue(encoder.encode("admin123").startsWith("md5$"));
    }
}
