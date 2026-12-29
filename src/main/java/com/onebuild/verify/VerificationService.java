package com.onebuild.verify;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 部署后验证步骤配置校验/加解密/视图与单步探测。
 *
 * <p>验证步骤属于用户自定义步骤的一种可选模式（config_json.mode=VERIFY_HTTP）；
 * 敏感请求头值使用现有 {@link CryptoService} 加密存储，接口回显统一脱敏为 {@value #MASK}。</p>
 */
@Service
public class VerificationService {

    public static final String MASK = VerificationConfig.SECRET_MASK;
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "host", "content-length", "connection", "upgrade", "expect", "transfer-encoding");
    private static final int MAX_HEADERS = 20;

    private final CryptoService crypto;
    private final AppProperties props;
    private final HttpProbeClient probeClient;

    public VerificationService(CryptoService crypto, AppProperties props, HttpProbeClient probeClient) {
        this.crypto = crypto;
        this.props = props;
        this.probeClient = probeClient;
    }

    public record HeaderInput(String key, String value, Boolean secret) {
    }

    public record Input(String url, String method, Integer expectedStatus, String expectedContent,
                        Integer delaySeconds, Integer timeoutSeconds, Integer intervalSeconds,
                        Integer requestTimeoutSeconds, List<HeaderInput> headers) {
    }

    /** 校验输入并生成入库 config_json（敏感头值加密；编辑留空保留旧值）。 */
    public String store(String previousConfigJson, Input input) {
        if (input == null) {
            throw ApiException.badRequest("验证步骤配置不能为空");
        }
        String url = input.url() == null ? "" : input.url().trim();
        if (url.isEmpty()) {
            throw ApiException.badRequest("探测地址 URL 不能为空");
        }
        if (url.length() > 2048) {
            throw ApiException.badRequest("探测地址 URL 长度不能超过 2048");
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw ApiException.badRequest("探测地址仅支持 http:// 或 https://");
        }
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null && uri.getRawAuthority() == null) {
                throw ApiException.badRequest("探测地址 URL 非法");
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("探测地址 URL 非法");
        }

        String method = input.method() == null || input.method().isBlank()
                ? "GET" : input.method().trim().toUpperCase(Locale.ROOT);
        if (!"GET".equals(method)) {
            throw ApiException.badRequest("验证步骤简单版仅支持 GET（复杂验证见 Sprint 3.x）");
        }

        int expectedStatus = input.expectedStatus() == null
                ? 200 : input.expectedStatus();
        if (expectedStatus < 100 || expectedStatus > 599) {
            throw ApiException.badRequest("期望状态码必须为 100-599");
        }
        String expectedContent = input.expectedContent() == null ? "" : input.expectedContent();
        if (expectedContent.length() > 2048) {
            throw ApiException.badRequest("期望响应内容长度不能超过 2048");
        }

        AppProperties.Verify vp = verifyProps();
        int delay = input.delaySeconds() == null ? vp.getDefaultDelaySeconds() : input.delaySeconds();
        if (delay < 0 || delay > 3600) {
            throw ApiException.badRequest("开始前延迟必须为 0-3600 秒");
        }
        int timeout = input.timeoutSeconds() == null
                ? vp.getDefaultTimeoutSeconds() : input.timeoutSeconds();
        if (timeout < 1 || timeout > 3600) {
            throw ApiException.badRequest("总超时必须为 1-3600 秒");
        }
        int interval = input.intervalSeconds() == null
                ? vp.getDefaultIntervalSeconds() : input.intervalSeconds();
        if (interval < 0 || interval > 3600) {
            throw ApiException.badRequest("重试间隔必须为 0-3600 秒");
        }
        int requestTimeout = input.requestTimeoutSeconds() == null
                ? vp.getDefaultRequestTimeoutSeconds() : input.requestTimeoutSeconds();
        if (requestTimeout < 1 || requestTimeout > 600) {
            throw ApiException.badRequest("单次请求超时必须为 1-600 秒");
        }

        List<HeaderInput> inputs = input.headers() == null ? List.of() : input.headers();
        if (inputs.size() > MAX_HEADERS) {
            throw ApiException.badRequest("自定义请求头最多 " + MAX_HEADERS + " 项");
        }
        Map<String, String> previousStored = previousSecretValues(previousConfigJson);
        Set<String> seen = new HashSet<>();
        JSONArray storedHeaders = new JSONArray();
        for (HeaderInput header : inputs) {
            if (header == null) {
                continue;
            }
            String key = header.key() == null ? "" : header.key().trim();
            if (key.isEmpty() || key.length() > 128) {
                throw ApiException.badRequest("请求头 Key 长度必须为 1-128");
            }
            if (!HEADER_NAME.matcher(key).matches()) {
                throw ApiException.badRequest("请求头 Key 非法: " + key);
            }
            if (RESTRICTED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                throw ApiException.badRequest("请求头 Key 不允许: " + key);
            }
            String lowerKey = key.toLowerCase(Locale.ROOT);
            if (!seen.add(lowerKey)) {
                throw ApiException.badRequest("请求头 Key 重复: " + key);
            }
            String value = header.value() == null ? "" : header.value();
            if (value.length() > 2048) {
                throw ApiException.badRequest("请求头 Value 长度不能超过 2048");
            }
            boolean secret = Boolean.TRUE.equals(header.secret());
            String storedValue;
            if (secret) {
                if (value.isBlank() || MASK.equals(value)) {
                    String old = previousStored.get(lowerKey);
                    if (old == null) {
                        throw ApiException.badRequest("敏感请求头 " + key + " 的值不能为空");
                    }
                    storedValue = old;
                } else {
                    storedValue = crypto.encrypt(value);
                }
            } else {
                storedValue = value;
            }
            JSONObject item = JSONUtil.createObj();
            item.set("key", key);
            item.set("value", storedValue);
            item.set("secret", secret);
            storedHeaders.add(item);
        }

        JSONObject stored = JSONUtil.createObj();
        stored.set("mode", VerificationConfig.MODE_VERIFY_HTTP);
        stored.set("url", url);
        stored.set("method", method);
        stored.set("expectedStatus", expectedStatus);
        stored.set("expectedContent", expectedContent);
        stored.set("delaySeconds", delay);
        stored.set("timeoutSeconds", timeout);
        stored.set("intervalSeconds", interval);
        stored.set("requestTimeoutSeconds", requestTimeout);
        stored.set("headers", storedHeaders);
        return stored.toString();
    }

    /** 从 config_json 解析是否为验证步骤。 */
    public boolean isVerify(String configJson) {
        return VerificationConfig.MODE_VERIFY_HTTP.equals(parse(configJson).getStr("mode"));
    }

    /** 返回步骤视图中的 verify 字段（secret header 脱敏）；非验证步骤返回 null。 */
    public Map<String, Object> view(String configJson) {
        JSONObject obj = parse(configJson);
        if (!VerificationConfig.MODE_VERIFY_HTTP.equals(obj.getStr("mode"))) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("url", obj.getStr("url", ""));
        map.put("method", obj.getStr("method", "GET"));
        map.put("expectedStatus", obj.getInt("expectedStatus", 200));
        map.put("expectedContent", obj.getStr("expectedContent", ""));
        map.put("delaySeconds", obj.getInt("delaySeconds", 0));
        map.put("timeoutSeconds", obj.getInt("timeoutSeconds", 60));
        map.put("intervalSeconds", obj.getInt("intervalSeconds", 2));
        map.put("requestTimeoutSeconds", obj.getInt("requestTimeoutSeconds", 5));
        List<Map<String, Object>> headers = new ArrayList<>();
        JSONArray array = obj.getJSONArray("headers");
        if (array != null) {
            for (Object raw : array) {
                if (!(raw instanceof JSONObject item)) {
                    continue;
                }
                Map<String, Object> header = new LinkedHashMap<>();
                boolean secret = Boolean.TRUE.equals(item.getBool("secret", false));
                header.put("key", item.getStr("key", ""));
                header.put("value", secret ? MASK : item.getStr("value", ""));
                header.put("secret", secret);
                headers.add(header);
            }
        }
        map.put("headers", headers);
        return map;
    }

    /** 执行时读取配置并解密敏感请求头；非验证步骤返回 null；配置损坏抛 IllegalStateException。 */
    public VerificationConfig loadForExecution(String configJson) {
        JSONObject obj = parse(configJson);
        if (!VerificationConfig.MODE_VERIFY_HTTP.equals(obj.getStr("mode"))) {
            return null;
        }
        try {
            List<VerificationConfig.Header> headers = new ArrayList<>();
            JSONArray array = obj.getJSONArray("headers");
            if (array != null) {
                for (Object raw : array) {
                    if (!(raw instanceof JSONObject item)) {
                        continue;
                    }
                    boolean secret = Boolean.TRUE.equals(item.getBool("secret", false));
                    String value = item.getStr("value", "");
                    if (secret) {
                        value = crypto.decrypt(value);
                    }
                    headers.add(new VerificationConfig.Header(item.getStr("key", ""), value, secret));
                }
            }
            return new VerificationConfig(
                    obj.getStr("url", ""),
                    obj.getStr("method", "GET"),
                    obj.getInt("expectedStatus", 200),
                    obj.getStr("expectedContent", ""),
                    obj.getInt("delaySeconds", 0),
                    obj.getInt("timeoutSeconds", 60),
                    obj.getInt("intervalSeconds", 2),
                    obj.getInt("requestTimeoutSeconds", 5),
                    headers);
        } catch (Exception e) {
            throw new IllegalStateException("验证步骤配置解析失败");
        }
    }

    public boolean matches(VerificationConfig config, ProbeAttempt attempt) {
        if (attempt == null || !attempt.hasResponse()
                || attempt.statusCode() != config.expectedStatus()) {
            return false;
        }
        String expected = config.expectedContent();
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        return attempt.body() != null && attempt.body().contains(expected);
    }

    /** 单步测试：单次 GET（不循环、不含 delay）。 */
    public Map<String, Object> test(String configJson) {
        VerificationConfig config = loadForExecution(configJson);
        if (config == null) {
            throw ApiException.badRequest("当前步骤不是部署后验证步骤");
        }
        ProbeAttempt attempt = probeClient.get(config, config.requestTimeoutSeconds() * 1000L);
        boolean success = matches(config, attempt);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", success);
        result.put("statusCode", attempt.hasResponse() ? attempt.statusCode() : null);
        result.put("excerpt", attempt.excerpt());
        result.put("elapsedMs", attempt.elapsedMs());
        result.put("timedOut", attempt.timedOut());
        if (success) {
            result.put("message", "验证通过: HTTP " + attempt.statusCode());
        } else if (attempt.hasResponse()) {
            result.put("message", "验证失败: HTTP " + attempt.statusCode()
                    + "（期望 " + config.expectedStatus() + "）");
        } else {
            result.put("message", attempt.timedOut()
                    ? "验证超时: 请求超时" : "验证失败: " + (attempt.error() == null ? "无有效响应" : attempt.error()));
        }
        return result;
    }

    public String summarize(ProbeAttempt attempt) {
        if (attempt == null) {
            return "无响应";
        }
        if (attempt.hasResponse()) {
            String excerpt = attempt.excerpt() == null ? "" : attempt.excerpt();
            String masked = Masking.mask(excerpt);
            if (masked.length() > 200) {
                masked = masked.substring(0, 200);
            }
            return "HTTP " + attempt.statusCode() + (masked.isEmpty() ? "" : " " + masked);
        }
        return attempt.timedOut() ? "请求超时" : ("无有效响应" + (attempt.error() == null ? "" : ": " + attempt.error()));
    }

    private Map<String, String> previousSecretValues(String configJson) {
        Map<String, String> result = new LinkedHashMap<>();
        if (configJson == null || configJson.isBlank()) {
            return result;
        }
        JSONObject obj = parse(configJson);
        if (!VerificationConfig.MODE_VERIFY_HTTP.equals(obj.getStr("mode"))) {
            return result;
        }
        JSONArray array = obj.getJSONArray("headers");
        if (array != null) {
            for (Object raw : array) {
                if (!(raw instanceof JSONObject item)) {
                    continue;
                }
                if (Boolean.TRUE.equals(item.getBool("secret", false))) {
                    String key = item.getStr("key", "");
                    String value = item.getStr("value", "");
                    if (!key.isBlank() && value != null && !value.isBlank()) {
                        result.put(key.toLowerCase(Locale.ROOT), value);
                    }
                }
            }
        }
        return result;
    }

    private JSONObject parse(String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private AppProperties.Verify verifyProps() {
        AppProperties.Verify verify = props.getVerify();
        return verify == null ? new AppProperties.Verify() : verify;
    }
}
