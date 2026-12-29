package com.onebuild.token;

import com.onebuild.common.ApiException;
import com.onebuild.common.Sha256Util;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 触发令牌格式（2.5 固定口径）：
 * 前缀 glo_/pro_/env_ + 15 位大小写字母数字混合随机串，总长 19，至少含大写、小写、数字各 1。
 */
public final class TriggerTokenFormat {

    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_PROJECT = "PROJECT";
    public static final String SCOPE_ENVIRONMENT = "ENVIRONMENT";
    public static final int RANDOM_LENGTH = 15;
    public static final int TOTAL_LENGTH = 19;

    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String DIGIT = "0123456789";
    private static final String ALL = UPPER + LOWER + DIGIT;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern PATTERN = Pattern.compile(
            "^(glo|pro|env)_(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])[A-Za-z0-9]{" + RANDOM_LENGTH + "}$");

    private TriggerTokenFormat() {
    }

    public static String normalizeScope(String scopeType) {
        String value = scopeType == null ? "" : scopeType.trim().toUpperCase();
        if (!List.of(SCOPE_GLOBAL, SCOPE_PROJECT, SCOPE_ENVIRONMENT).contains(value)) {
            throw ApiException.badRequest("令牌作用域必须为 GLOBAL / PROJECT / ENVIRONMENT");
        }
        return value;
    }

    public static String prefixOf(String scopeType) {
        return switch (normalizeScope(scopeType)) {
            case SCOPE_GLOBAL -> "glo_";
            case SCOPE_PROJECT -> "pro_";
            default -> "env_";
        };
    }

    public static String mask(String scopeType) {
        return prefixOf(scopeType) + "*".repeat(RANDOM_LENGTH);
    }

    public static String maskRaw(String raw) {
        if (raw == null || raw.length() < 4) {
            return "*".repeat(TOTAL_LENGTH);
        }
        return raw.substring(0, 4) + "*".repeat(RANDOM_LENGTH);
    }

    public static boolean isValid(String raw) {
        return raw != null && PATTERN.matcher(raw).matches();
    }

    public static String scopeTypeOfRaw(String raw) {
        if (raw == null || raw.length() < 4) {
            throw ApiException.badRequest("令牌格式非法");
        }
        return switch (raw.substring(0, 4)) {
            case "glo_" -> SCOPE_GLOBAL;
            case "pro_" -> SCOPE_PROJECT;
            case "env_" -> SCOPE_ENVIRONMENT;
            default -> throw ApiException.badRequest("令牌前缀非法");
        };
    }

    public static String generate(String scopeType) {
        String prefix = prefixOf(scopeType);
        List<Character> chars = new ArrayList<>(RANDOM_LENGTH);
        chars.add(randomChar(UPPER));
        chars.add(randomChar(LOWER));
        chars.add(randomChar(DIGIT));
        for (int i = 3; i < RANDOM_LENGTH; i++) {
            chars.add(randomChar(ALL));
        }
        Collections.shuffle(chars, RANDOM);
        StringBuilder sb = new StringBuilder(prefix);
        for (Character ch : chars) {
            sb.append(ch);
        }
        String raw = sb.toString();
        if (!isValid(raw)) {
            throw new IllegalStateException("令牌生成结果不符合固定格式");
        }
        return raw;
    }

    public static String hash(String raw) {
        return Sha256Util.hex(raw);
    }

    private static char randomChar(String charset) {
        return charset.charAt(RANDOM.nextInt(charset.length()));
    }
}
