package com.onebuild.token;

import com.onebuild.common.ApiException;
import com.onebuild.common.Sha256Util;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TriggerTokenFormatTest {

    private static final Pattern FIXED = Pattern.compile(
            "^(glo|pro|env)_(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])[A-Za-z0-9]{15}$");

    @Test
    void generatedTokensMatchFixedFormatForAllScopes() {
        Set<String> seen = new HashSet<>();
        for (String scope : new String[]{"GLOBAL", "PROJECT", "ENVIRONMENT"}) {
            String prefix = TriggerTokenFormat.prefixOf(scope);
            for (int i = 0; i < 200; i++) {
                String raw = TriggerTokenFormat.generate(scope);
                assertEquals(19, raw.length(), "总长必须为 19");
                assertTrue(raw.startsWith(prefix), "前缀必须与作用域一致: " + raw);
                assertTrue(FIXED.matcher(raw).matches(), "必须符合固定正则: " + raw);
                String suffix = raw.substring(4);
                assertTrue(suffix.chars().anyMatch(Character::isUpperCase));
                assertTrue(suffix.chars().anyMatch(Character::isLowerCase));
                assertTrue(suffix.chars().anyMatch(Character::isDigit));
                assertTrue(TriggerTokenFormat.isValid(raw));
                assertTrue(seen.add(raw), "随机令牌不应重复");
            }
        }
    }

    @Test
    void maskIsPrefixPlusFifteenStars() {
        assertEquals("glo_" + "*".repeat(15), TriggerTokenFormat.mask("GLOBAL"));
        assertEquals("pro_" + "*".repeat(15), TriggerTokenFormat.mask("PROJECT"));
        assertEquals("env_" + "*".repeat(15), TriggerTokenFormat.mask("ENVIRONMENT"));
        assertEquals(19, TriggerTokenFormat.mask("ENVIRONMENT").length());
        String raw = "env_A7kQ9mZ2xP4tL8n";
        assertEquals("env_" + "*".repeat(15), TriggerTokenFormat.maskRaw(raw));
    }

    @Test
    void validationRejectsWrongPrefixLengthOrMissingCharacterClass() {
        assertTrue(TriggerTokenFormat.isValid("glo_aB3dE5fG7hJ9kLm"));
        assertTrue(TriggerTokenFormat.isValid("pro_K9mP3vW7yR2sT5q"));
        assertTrue(TriggerTokenFormat.isValid("env_A7kQ9mZ2xP4tL8n"));
        assertFalse(TriggerTokenFormat.isValid(null));
        assertFalse(TriggerTokenFormat.isValid("glb_aB3dE5fG7hJ9kLm"), "旧前缀 glb_ 不得通过");
        assertFalse(TriggerTokenFormat.isValid("GLO_aB3dE5fG7hJ9kLm"), "前缀必须小写");
        assertFalse(TriggerTokenFormat.isValid("glo_abcdefghijklmno"), "缺大写和数字");
        assertFalse(TriggerTokenFormat.isValid("glo_ABCDEFGHIJKLMNO"), "缺小写和数字");
        assertFalse(TriggerTokenFormat.isValid("glo_123456789012345"), "缺字母");
        assertFalse(TriggerTokenFormat.isValid("glo_aB3dE5fG7hJ9kL"), "短一位");
        assertFalse(TriggerTokenFormat.isValid("glo_aB3dE5fG7hJ9kLmN"), "长一位");
        assertFalse(TriggerTokenFormat.isValid("xxa_aB3dE5fG7hJ9kLm"), "前缀非法");
        assertFalse(TriggerTokenFormat.isValid("glo_aB3dE5fG7hJ9kL-"), "含非法字符");
    }

    @Test
    void scopeHelpersResolvePrefixAndScope() {
        assertEquals("glo_", TriggerTokenFormat.prefixOf("global"));
        assertEquals("pro_", TriggerTokenFormat.prefixOf("PROJECT"));
        assertEquals("env_", TriggerTokenFormat.prefixOf(" environment "));
        assertEquals("GLOBAL", TriggerTokenFormat.scopeTypeOfRaw("glo_aB3dE5fG7hJ9kLm"));
        assertEquals("PROJECT", TriggerTokenFormat.scopeTypeOfRaw("pro_aB3dE5fG7hJ9kLm"));
        assertEquals("ENVIRONMENT", TriggerTokenFormat.scopeTypeOfRaw("env_aB3dE5fG7hJ9kLm"));
        assertThrows(ApiException.class, () -> TriggerTokenFormat.scopeTypeOfRaw("xxx_aB3dE5fG7hJ9kLm"));
        assertThrows(ApiException.class, () -> TriggerTokenFormat.scopeTypeOfRaw("glb_aB3dE5fG7hJ9kLm"));
        assertThrows(ApiException.class, () -> TriggerTokenFormat.normalizeScope("PERSONAL"));
    }

    @Test
    void hashUsesSha256AndDiffersFromRaw() {
        String raw = "env_A7kQ9mZ2xP4tL8n";
        String hash = TriggerTokenFormat.hash(raw);
        assertEquals(Sha256Util.hex(raw), hash);
        assertEquals(64, hash.length());
        assertNotEquals(raw, hash);
    }
}
