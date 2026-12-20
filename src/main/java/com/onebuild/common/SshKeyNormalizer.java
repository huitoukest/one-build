package com.onebuild.common;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SSH 私钥文本规范化。
 *
 * <p>OpenSSH（尤其是 Windows 版）对私钥格式较严格：缺少末尾换行、UTF-8 BOM、
 * CRLF/混杂行尾、首尾空白、以及复制粘贴导致 PEM 头/尾/正文被空格折叠到同一行，
 * 都会导致 {@code Load key ...: invalid format}。写入临时私钥文件或加密存储前统一规范为：
 * 无 BOM、LF 行尾、首尾无多余空白、PEM 头尾各占一行、正文按 64 列换行、恰好一个末尾换行。</p>
 */
public final class SshKeyNormalizer {

    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+?)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final int WRAP = 64;

    private SshKeyNormalizer() {
    }

    /**
     * 规范化私钥文本；空值/纯空白返回空串，非空结果始终以单个 {@code \n} 结尾。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String key = raw.replace("\r\n", "\n").replace('\r', '\n');
        // 兼容把换行写成字面量 \n / \r\n 的粘贴内容（base64 与 PEM 头尾均不会含反斜杠）
        key = key.replace("\\r\\n", "\n").replace("\\n", "\n").replace("\\r", "\n");
        while (key.startsWith("\uFEFF")) {
            key = key.substring(1);
        }
        key = key.strip();
        if (key.isEmpty()) {
            return "";
        }
        Matcher matcher = PEM.matcher(key);
        if (matcher.find()) {
            String label = matcher.group(1).strip();
            String body = matcher.group(2).replaceAll("\\s+", "");
            if (!body.isEmpty() && body.matches("[A-Za-z0-9+/=]+")) {
                StringBuilder sb = new StringBuilder();
                sb.append("-----BEGIN ").append(label).append("-----\n");
                for (int i = 0; i < body.length(); i += WRAP) {
                    sb.append(body, i, Math.min(body.length(), i + WRAP)).append('\n');
                }
                sb.append("-----END ").append(label).append("-----\n");
                return sb.toString();
            }
        }
        return key + "\n";
    }

    /**
     * 判断原始输入是否可规范化为私钥格式（含 BEGIN/END 标记及多行结构）。
     * 公钥（ssh-rsa/ssh-ed25519 开头）与 PuTTY PPK 会返回 false。
     */
    public static boolean isPrivateKeyFormat(String raw) {
        String key = normalize(raw);
        if (key.isEmpty()) {
            return false;
        }
        return key.startsWith("-----BEGIN ") && key.contains("PRIVATE KEY-----")
                && key.contains("\n-----END ");
    }
}
