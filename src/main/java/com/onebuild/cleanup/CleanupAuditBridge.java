package com.onebuild.cleanup;

import com.onebuild.common.Masking;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;

/**
 * 可选审计/归属桥接。
 *
 * <p>审计与归属服务由并行模块提供；此处按 bean 名/类型反射调用，缺失或失败只记 WARN，
 * 不影响清理与保留主流程。待并行模块落地后主协调者可直接改为强类型注入。
 */
public final class CleanupAuditBridge {

    private static final Logger log = LoggerFactory.getLogger(CleanupAuditBridge.class);
    private static final String AUDIT_SERVICE = "com.onebuild.audit.AuditService";
    private static final String OWNER_SERVICE = "com.onebuild.common.OwnerService";

    private CleanupAuditBridge() {
    }

    public static void record(ApplicationContext ctx, String action, String targetType,
                              String targetId, String detail) {
        if (ctx == null) {
            return;
        }
        try {
            Object bean = lookup(ctx, AUDIT_SERVICE, "auditService");
            if (bean == null) {
                return;
            }
            Method method = bean.getClass().getMethod("record",
                    String.class, String.class, String.class, String.class);
            String safeDetail = Masking.mask(detail == null ? "" : detail);
            if (safeDetail.length() > 4000) {
                safeDetail = safeDetail.substring(0, 4000);
            }
            method.invoke(bean, action, targetType, targetId, safeDetail);
        } catch (Exception e) {
            log.warn("写入清理审计失败（已忽略）: action={}, targetType={}", action, targetType, e);
        }
    }

    /** 当前登录用户资源归属 id；系统/未登录/桥接不可用时返回 null。 */
    public static Long currentOwnerId(ApplicationContext ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            Object bean = lookup(ctx, OWNER_SERVICE, "ownerService");
            if (bean == null) {
                return null;
            }
            Object value = bean.getClass().getMethod("currentOwnerId").invoke(bean);
            return value instanceof Long id ? id : null;
        } catch (Exception e) {
            log.debug("读取当前归属 id 失败（已忽略）", e);
            return null;
        }
    }

    private static Object lookup(ApplicationContext ctx, String className, String beanName) {
        try {
            Class<?> type = Class.forName(className);
            return ctx.getBean(type);
        } catch (ClassNotFoundException e) {
            try {
                return ctx.getBean(beanName);
            } catch (Exception ignored) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
    }
}
