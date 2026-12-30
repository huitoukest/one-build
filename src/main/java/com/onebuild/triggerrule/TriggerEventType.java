package com.onebuild.triggerrule;

import com.onebuild.common.ApiException;

/** 触发规则事件类型（单选）。 */
public enum TriggerEventType {
    PUSH, TAG, MR_MERGED, CRON, SVN_COMMIT;

    public static TriggerEventType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("事件类型必选");
        }
        try {
            return TriggerEventType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("事件类型必须为 PUSH / TAG / MR_MERGED / CRON / SVN_COMMIT");
        }
    }
}
