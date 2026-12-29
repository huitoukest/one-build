package com.onebuild.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

/** 各 Git 平台 Webhook 验签（常量时间比较）。 */
public final class WebhookSignatures {

    private WebhookSignatures() {
    }

    public static boolean constantEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static String hmacSha256Hex(String secret, String body) {
        return toHex(hmacSha256(secret, body));
    }

    public static boolean githubValid(String signatureHeader, String secret, String body) {
        if (signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        String expected = "sha256=" + hmacSha256Hex(secret, body == null ? "" : body);
        return constantEquals(signatureHeader.trim(), expected);
    }

    public static boolean giteaValid(String signatureHeader, String secret, String body) {
        if (signatureHeader == null) {
            return false;
        }
        return constantEquals(signatureHeader.trim(), hmacSha256Hex(secret, body == null ? "" : body));
    }

    public static boolean giteeValid(Map<String, String> headers, String secret, String body) {
        String token = header(headers, "X-Gitee-Token");
        if (token == null) {
            return false;
        }
        String timestamp = header(headers, "X-Gitee-Timestamp");
        if (timestamp == null) {
            // 密码模式：X-Gitee-Token 即令牌值
            return constantEquals(token, secret);
        }
        // 签名模式：URLEncoded(Base64(HMAC-SHA256(secret, timestamp + "\n" + secret)))
        try {
            long ts = Long.parseLong(timestamp);
            long now = System.currentTimeMillis();
            if (Math.abs(now - ts) > 3600_000L) {
                return false;
            }
            String stringToSign = timestamp + "\n" + secret;
            byte[] mac = hmacSha256(secret, stringToSign);
            String encoded = URLEncoder.encode(Base64.getEncoder().encodeToString(mac), StandardCharsets.UTF_8);
            return constantEquals(token, encoded);
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] hmacSha256(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static String header(Map<String, String> headers, String name) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                String value = entry.getValue();
                return value == null || value.isBlank() ? null : value.trim();
            }
        }
        return null;
    }
}
