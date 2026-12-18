package com.onebuild.common;

import java.util.Comparator;
import java.util.List;

/**
 * 精确秘密擦除：把已知秘密原文替换为掩码，再叠加通用正则脱敏。
 *
 * <p>与 {@link Masking} 的分工：Masking 负责无固定原文的通用模式（URL 凭据、Authorization、
 * token=/password= 键值、私钥块）；本类负责把运行时解密出的 token/密码/私钥全文逐字替换，
 * 防止 git 输出把它们原样带出。两类都幂等，可重复调用。
 */
public final class SecretScrubber {

    private static final String MASK = "***";
    private static final int MAX_LENGTH = 500;

    private SecretScrubber() {
    }

    /**
     * 擦除文本中的已知秘密并截断到安全长度。
     *
     * @param text 原始文本，可为 null
     * @param secrets 已知秘密原文列表，可为 null；空白项忽略
     * @return 脱敏后的文本（null 输入返回 null）
     */
    public static String scrub(String text, List<String> secrets) {
        if (text == null) {
            return null;
        }
        String result = text;
        if (secrets != null) {
            List<String> sorted = secrets.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .distinct()
                    .sorted(Comparator.comparingInt(String::length).reversed())
                    .toList();
            for (String secret : sorted) {
                result = result.replace(secret, MASK);
            }
        }
        result = Masking.mask(result);
        return truncate(result, MAX_LENGTH);
    }

    private static String truncate(String text, int max) {
        String trimmed = text.strip();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }
}
