package com.onebuild.verify;

import com.onebuild.common.Masking;
import com.onebuild.common.SecretScrubber;
import com.onebuild.config.AppProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 部署后验证单次 GET 探测客户端（JDK HttpClient，无重定向、响应体最多 maxResponseBytes）。
 */
@Component
public class HttpProbeClient {

    private final AppProperties props;

    public HttpProbeClient(AppProperties props) {
        this.props = props;
    }

    public ProbeAttempt get(VerificationConfig config, long timeoutMillis) {
        long timeout = Math.max(1L, timeoutMillis);
        long start = System.currentTimeMillis();
        List<String> secrets = config.headers().stream()
                .filter(h -> h.secret() && h.value() != null && !h.value().isBlank())
                .map(VerificationConfig.Header::value)
                .toList();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(timeout))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.url()))
                    .timeout(Duration.ofMillis(timeout))
                    .GET();
            for (VerificationConfig.Header header : config.headers()) {
                builder.header(header.key(), header.value() == null ? "" : header.value());
            }
            HttpResponse<InputStream> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            String body = readLimited(response.body(), maxResponseBytes());
            long elapsed = System.currentTimeMillis() - start;
            return new ProbeAttempt(true, response.statusCode(), body, excerpt(body, secrets),
                    elapsed, null, false, false);
        } catch (HttpTimeoutException e) {
            return new ProbeAttempt(false, 0, null, null,
                    System.currentTimeMillis() - start, "请求超时", true, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProbeAttempt(false, 0, null, null,
                    System.currentTimeMillis() - start, "请求已中断", false, true);
        } catch (Exception e) {
            return new ProbeAttempt(false, 0, null, null,
                    System.currentTimeMillis() - start,
                    SecretScrubber.scrub(Masking.mask(safeMessage(e)), secrets), false, false);
        }
    }

    private String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

    private String readLimited(InputStream stream, int maxBytes) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            int limit = Math.max(1, maxBytes);
            byte[] buffer = new byte[Math.min(8192, limit)];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int remaining = limit;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private int maxResponseBytes() {
        int value = 65536;
        try {
            if (props.getVerify() != null && props.getVerify().getMaxResponseBytes() > 0) {
                value = props.getVerify().getMaxResponseBytes();
            }
        } catch (Exception ignored) {
            // 兼容测试手工构造无 verify 分组的 AppProperties
        }
        return value;
    }

    /** 响应摘要：先脱敏（精确擦除秘密 + 通用 Masking）再截断至 500 字符。 */
    public static String excerpt(String body, List<String> secrets) {
        if (body == null) {
            return null;
        }
        String normalized = body
                .replace("\r\n", " ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .trim();
        String scrubbed = SecretScrubber.scrub(normalized, secrets);
        if (scrubbed == null) {
            return null;
        }
        return scrubbed.length() > 500 ? scrubbed.substring(0, 500) : scrubbed;
    }
}
