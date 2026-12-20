package com.onebuild.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * 内部工具简化口令编码：md5 + 随机盐。
 *
 * <p>存储格式 {@code md5$<salt>$<md5Hex>}，其中 salt 为 16 字节随机十六进制，
 * 摘要为 {@code MD5(salt + ":" + rawPassword)} 的小写十六进制。数据库与接口均不保存/回显明文。
 * 仅保留对既有 bcrypt 行（{@code $2*}）的校验兼容，新写入一律使用 md5+salt。</p>
 */
public class Md5SaltPasswordEncoder implements PasswordEncoder {

    public static final String PREFIX = "md5$";
    private static final int SALT_BYTES = 16;

    private final SecureRandom random = new SecureRandom();
    private final BCryptPasswordEncoder legacyBcrypt = new BCryptPasswordEncoder();

    @Override
    public String encode(CharSequence rawPassword) {
        if (rawPassword == null) {
            throw new IllegalArgumentException("密码不能为空");
        }
        String salt = randomHex(SALT_BYTES);
        return PREFIX + salt + "$" + md5Hex(salt, rawPassword.toString());
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (rawPassword == null || encodedPassword == null || encodedPassword.isEmpty()) {
            return false;
        }
        if (encodedPassword.startsWith(PREFIX)) {
            String[] parts = encodedPassword.split("\\$", -1);
            if (parts.length != 3 || parts[1].isEmpty() || parts[2].isEmpty()) {
                return false;
            }
            String actual = md5Hex(parts[1], rawPassword.toString());
            return MessageDigest.isEqual(
                    actual.getBytes(StandardCharsets.US_ASCII),
                    parts[2].getBytes(StandardCharsets.US_ASCII));
        }
        if (encodedPassword.startsWith("$2")) {
            try {
                return legacyBcrypt.matches(rawPassword, encodedPassword);
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    private String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private String md5Hex(String salt, String password) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            digest.update(salt.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) ':');
            digest.update(password.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 不可用", e);
        }
    }
}
