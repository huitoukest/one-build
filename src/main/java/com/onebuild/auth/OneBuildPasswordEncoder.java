package com.onebuild.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 统一口令编码器（2.4）：新写入一律 bcrypt，校验兼容既有 {@code md5$salt$hash}。
 *
 * <p>bcrypt 使用 Spring Security 默认强度（10）；旧 md5 格式摘要为
 * {@code MD5(salt + ":" + rawPassword)} 的小写十六进制，登录成功后惰性升级为 bcrypt。</p>
 */
public class OneBuildPasswordEncoder implements PasswordEncoder {

    private static final String MD5_PREFIX = "md5$";
    private static final String BCRYPT_PREFIX = "$2";

    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    @Override
    public String encode(CharSequence rawPassword) {
        if (rawPassword == null) {
            throw new IllegalArgumentException("密码不能为空");
        }
        return bcrypt.encode(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (rawPassword == null || encodedPassword == null || encodedPassword.isEmpty()) {
            return false;
        }
        if (encodedPassword.startsWith(BCRYPT_PREFIX)) {
            try {
                return bcrypt.matches(rawPassword, encodedPassword);
            } catch (Exception e) {
                return false;
            }
        }
        if (encodedPassword.startsWith(MD5_PREFIX)) {
            String[] parts = encodedPassword.split("\\$", -1);
            if (parts.length != 3 || parts[1].isEmpty() || parts[2].isEmpty()) {
                return false;
            }
            String actual = md5Hex(parts[1], rawPassword.toString());
            return MessageDigest.isEqual(
                    actual.getBytes(StandardCharsets.US_ASCII),
                    parts[2].getBytes(StandardCharsets.US_ASCII));
        }
        return false;
    }

    private static String md5Hex(String salt, String password) {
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
