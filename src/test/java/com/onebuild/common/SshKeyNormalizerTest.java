package com.onebuild.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SshKeyNormalizerTest {

    private static final String KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAB3NzaC1\n"
            + "-----END OPENSSH PRIVATE KEY-----";

    @Test
    void addsMissingTrailingNewline() {
        assertEquals(KEY + "\n", SshKeyNormalizer.normalize(KEY));
    }

    @Test
    void normalizesCrlfBomAndWhitespace() {
        String raw = "\uFEFF\r\n  " + KEY.replace("\n", "\r\n") + "  \r\n\r\n";
        assertEquals(KEY + "\n", SshKeyNormalizer.normalize(raw));
        String lf = KEY + "\n\n";
        assertEquals(KEY + "\n", SshKeyNormalizer.normalize(lf));
    }

    @Test
    void normalizesCollapsedSingleLinePemKey() {
        String collapsed = "-----BEGIN RSA PRIVATE KEY----- AAAAB3NzaC1yc2EAAAADAQABAAABgQ "
                + "-----END RSA PRIVATE KEY-----";
        assertEquals("-----BEGIN RSA PRIVATE KEY-----\nAAAAB3NzaC1yc2EAAAADAQABAAABgQ\n"
                + "-----END RSA PRIVATE KEY-----\n", SshKeyNormalizer.normalize(collapsed));
        // 多行正文被空格折叠时按 64 列重新换行
        String body = "A".repeat(130);
        String collapsedLong = "-----BEGIN OPENSSH PRIVATE KEY----- " + body
                + " -----END OPENSSH PRIVATE KEY-----";
        String expected = "-----BEGIN OPENSSH PRIVATE KEY-----\n" + "A".repeat(64) + "\n"
                + "A".repeat(64) + "\n" + "A".repeat(2) + "\n-----END OPENSSH PRIVATE KEY-----\n";
        assertEquals(expected, SshKeyNormalizer.normalize(collapsedLong));
    }

    @Test
    void normalizesLiteralEscapedNewlines() {
        String escaped = "-----BEGIN RSA PRIVATE KEY-----\\nAAAAB3NzaC1\\n"
                + "-----END RSA PRIVATE KEY-----";
        assertEquals("-----BEGIN RSA PRIVATE KEY-----\nAAAAB3NzaC1\n"
                + "-----END RSA PRIVATE KEY-----\n", SshKeyNormalizer.normalize(escaped));
    }

    @Test
    void normalizesQuotedOrFencedKeyAndValidatesPrivateKeyFormat() {
        String fenced = "```\n  \"" + KEY.replace("\n", " ") + "\"  \n```";
        assertEquals(KEY + "\n", SshKeyNormalizer.normalize(fenced));
        assertTrue(SshKeyNormalizer.isPrivateKeyFormat(KEY));
        assertTrue(SshKeyNormalizer.isPrivateKeyFormat(KEY.replace("\n", " ")));
        assertFalse(SshKeyNormalizer.isPrivateKeyFormat("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5 user@host"));
        assertFalse(SshKeyNormalizer.isPrivateKeyFormat("PuTTY-User-Key-File-2: ssh-rsa"));
        assertFalse(SshKeyNormalizer.isPrivateKeyFormat("not-a-key"));
    }

    @Test
    void blankKeyReturnsEmpty() {
        assertEquals("", SshKeyNormalizer.normalize(null));
        assertEquals("", SshKeyNormalizer.normalize("  \r\n\t "));
    }
}
