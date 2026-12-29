package com.onebuild.cleanup;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** 清理触发事件预置。 */
public enum CleanupTriggerEvent {
    DEPLOY_BEFORE,
    DEPLOY_AFTER,
    TASK_SUCCESS,
    DAILY,
    MANUAL;

    public static CleanupTriggerEvent parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("清理触发事件不能为空");
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("不支持的清理触发事件: " + Masking.mask(raw));
        }
    }

    /** 解析 List/逗号字符串，去重保序；为空或含非法值返回 400。 */
    public static List<CleanupTriggerEvent> parseList(Object raw) {
        List<String> tokens = new ArrayList<>();
        if (raw instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (item == null) {
                    continue;
                }
                addTokens(tokens, String.valueOf(item));
            }
        } else if (raw instanceof String text) {
            addTokens(tokens, text);
        }
        if (tokens.isEmpty()) {
            throw ApiException.badRequest("清理触发事件不能为空");
        }
        LinkedHashSet<CleanupTriggerEvent> result = new LinkedHashSet<>();
        for (String token : tokens) {
            result.add(parse(token));
        }
        return List.copyOf(result);
    }

    private static void addTokens(List<String> target, String text) {
        for (String part : text.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                target.add(value);
            }
        }
    }

    public static String join(Collection<CleanupTriggerEvent> events) {
        List<String> names = new ArrayList<>();
        for (CleanupTriggerEvent event : events) {
            names.add(event.name());
        }
        return String.join(",", names);
    }
}
