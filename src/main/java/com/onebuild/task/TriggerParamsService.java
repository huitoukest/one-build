package com.onebuild.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 触发参数统一校验/规范化与脱敏视图（2.8）。
 *
 * <p>入库和 OB_TRIGGER_PARAMS 注入均为规范化 JSON 对象原文；对外 API 仅返回脱敏视图。</p>
 */
@Service
public class TriggerParamsService {

    public static final int MAX_PARAMS_CHARS = 8192;
    private static final String MASK = "******";

    /** 敏感键片段（键名大小写不敏感，忽略 '-'/'_'）；命中即替换整值为 MASK。 */
    private static final List<String> SENSITIVE_KEYS = List.of(
            "password", "passwd", "pwd", "secret", "token",
            "api-key", "access-key", "private-key", "authorization", "credential");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** null/空白 → null；JSON 对象（Map/JSONObject/合法 JSON 对象字符串）→ 紧凑 JSON；其余 400。 */
    public String normalize(Object params) {
        if (params == null) {
            return null;
        }
        JsonNode node;
        if (params instanceof String raw) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            if (trimmed.length() > MAX_PARAMS_CHARS) {
                throw ApiException.badRequest("触发参数过大，上限 " + MAX_PARAMS_CHARS + " 字符");
            }
            try {
                node = MAPPER.readTree(trimmed);
            } catch (Exception e) {
                throw ApiException.badRequest("触发参数必须为合法 JSON 对象");
            }
        } else if (params instanceof Map<?, ?> || params instanceof JsonNode) {
            try {
                node = MAPPER.valueToTree(params);
            } catch (Exception e) {
                throw ApiException.badRequest("触发参数必须为 JSON 对象");
            }
        } else {
            throw ApiException.badRequest("触发参数必须为 JSON 对象，不支持数组或标量");
        }
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw ApiException.badRequest("触发参数必须为 JSON 对象，不支持数组或标量");
        }
        String compact;
        try {
            compact = MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            throw ApiException.badRequest("触发参数序列化失败");
        }
        if (compact.length() > MAX_PARAMS_CHARS) {
            throw ApiException.badRequest("触发参数过大，上限 " + MAX_PARAMS_CHARS + " 字符");
        }
        return compact;
    }

    /** 递归脱敏敏感键的值；解析失败回退通用 Masking.mask。 */
    public String maskedView(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(raw);
        } catch (Exception e) {
            return Masking.mask(raw);
        }
        if (node == null) {
            return null;
        }
        JsonNode masked = maskNode(node);
        try {
            return MAPPER.writeValueAsString(masked);
        } catch (Exception e) {
            return Masking.mask(raw);
        }
    }

    private JsonNode maskNode(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode result = MAPPER.createObjectNode();
            object.fields().forEachRemaining(entry -> {
                if (isSensitive(entry.getKey())) {
                    result.put(entry.getKey(), MASK);
                } else {
                    result.set(entry.getKey(), maskNode(entry.getValue()));
                }
            });
            return result;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode result = MAPPER.createArrayNode();
            for (JsonNode child : array) {
                result.add(maskNode(child));
            }
            return result;
        }
        return node.deepCopy();
    }

    private static boolean isSensitive(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        for (String sensitive : SENSITIVE_KEYS) {
            String word = sensitive.replace("-", "").replace("_", "");
            if (normalized.contains(word)) {
                return true;
            }
        }
        return false;
    }
}
