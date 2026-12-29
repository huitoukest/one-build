package com.onebuild.verify;

import java.util.List;

/**
 * 部署后验证步骤（VERIFY_HTTP）的运行配置。
 *
 * <p>简单探针：固定 GET，状态码 + 固定内容包含匹配；headers 为已解密后的请求头。</p>
 */
public record VerificationConfig(
        String url,
        String method,
        int expectedStatus,
        String expectedContent,
        int delaySeconds,
        int timeoutSeconds,
        int intervalSeconds,
        int requestTimeoutSeconds,
        List<Header> headers) {

    public static final String MODE_VERIFY_HTTP = "VERIFY_HTTP";
    public static final String MODE_SCRIPT = "SCRIPT";
    public static final String SECRET_MASK = "••••";

    public record Header(String key, String value, boolean secret) {
    }
}
