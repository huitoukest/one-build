package com.onebuild.cleanup;

import com.onebuild.config.AppProperties;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 读取全局清理/保留默认配置。
 *
 * <p>通过反射读取 {@code AppProperties.cleanup} 与 {@code AppProperties.retention}
 * （约定字段由配置模块提供），缺失时回退到设计默认值；这样清理模块与并行配置改动解耦。
 */
public final class CleanupDefaults {

    public static final boolean DEFAULT_ENABLED = true;
    public static final int DEFAULT_RETENTION_DAYS = 30;
    public static final CleanupTimeBasis DEFAULT_TIME_BASIS = CleanupTimeBasis.LAST_COMMIT_OR_LAST_USED;
    public static final List<CleanupTriggerEvent> DEFAULT_TRIGGER_EVENTS =
            List.of(CleanupTriggerEvent.DAILY);
    public static final int DEFAULT_KEEP_LATEST_COUNT = 20;
    public static final String DEFAULT_DAILY_CRON = "0 0 3 * * *";
    public static final int DEFAULT_TASK_DAYS = 180;
    public static final String DEFAULT_RETENTION_CRON = "0 30 3 * * *";

    public record CleanupConfig(boolean enabled, int retentionDays, CleanupTimeBasis timeBasis,
                                String includeRegex, String excludeRegex,
                                List<CleanupTriggerEvent> triggerEvents,
                                int keepLatestCount, String dailyCron) {
    }

    private CleanupDefaults() {
    }

    public static CleanupConfig from(AppProperties props) {
        Object cleanup = readGroup(props, "getCleanup");
        boolean enabled = readBoolean(cleanup, "getEnabled", DEFAULT_ENABLED);
        int retentionDays = readInt(cleanup, "getRetentionDays", DEFAULT_RETENTION_DAYS);
        CleanupTimeBasis timeBasis = CleanupTimeBasis.parse(readString(cleanup, "getTimeBasis",
                DEFAULT_TIME_BASIS.name()));
        String includeRegex = nullToEmpty(readString(cleanup, "getIncludeRegex", ""));
        String excludeRegex = nullToEmpty(readString(cleanup, "getExcludeRegex", ""));
        List<CleanupTriggerEvent> events = readEvents(cleanup, DEFAULT_TRIGGER_EVENTS);
        int keepLatestCount = readInt(cleanup, "getKeepLatestCount", DEFAULT_KEEP_LATEST_COUNT);
        String dailyCron = readString(cleanup, "getDailyCron", DEFAULT_DAILY_CRON);
        return new CleanupConfig(enabled, retentionDays, timeBasis, includeRegex, excludeRegex,
                events, keepLatestCount, dailyCron == null || dailyCron.isBlank()
                ? DEFAULT_DAILY_CRON : dailyCron);
    }

    /** 任务与日志保留天数；<=0 关闭。 */
    public static int retentionTaskDays(AppProperties props) {
        Object retention = readGroup(props, "getRetention");
        return readInt(retention, "getTaskDays", DEFAULT_TASK_DAYS);
    }

    private static Object readGroup(AppProperties props, String getter) {
        if (props == null) {
            return null;
        }
        try {
            Method method = props.getClass().getMethod(getter);
            return method.invoke(props);
        } catch (Exception e) {
            return null;
        }
    }

    private static Object readValue(Object group, String getter) {
        if (group == null) {
            return null;
        }
        try {
            return group.getClass().getMethod(getter).invoke(group);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean readBoolean(Object group, String getter, boolean fallback) {
        Object value = readValue(group, getter);
        if (value == null && getter.startsWith("get")) {
            value = readValue(group, "is" + getter.substring(3));
        }
        return value instanceof Boolean bool ? bool : fallback;
    }

    private static int readInt(Object group, String getter, int fallback) {
        Object value = readValue(group, getter);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static String readString(Object group, String getter, String fallback) {
        Object value = readValue(group, getter);
        return value instanceof String text ? text : fallback;
    }

    private static List<CleanupTriggerEvent> readEvents(Object group,
                                                        List<CleanupTriggerEvent> fallback) {
        Object value = readValue(group, "getTriggerEvents");
        try {
            List<CleanupTriggerEvent> parsed = CleanupTriggerEvent.parseList(value);
            return parsed.isEmpty() ? fallback : parsed;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 供配置读取与测试复用的字符串拆分。 */
    public static List<String> splitEvents(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result;
    }
}
