package com.onebuild.cleanup;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;

import java.util.Locale;

/** 清理判定的时间基准预置。 */
public enum CleanupTimeBasis {
    /** 最后提交时间（默认）。 */
    LAST_COMMIT,
    /** 最近引用/使用时间（auto_branch.last_used_at）。 */
    LAST_USED,
    /** 最后提交与最近使用二者较晚者。 */
    LAST_COMMIT_OR_LAST_USED,
    /** 自动分支记录创建时间。 */
    CREATED_AT;

    public static CleanupTimeBasis parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return LAST_COMMIT;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("不支持的清理时间基准: " + Masking.mask(raw));
        }
    }
}
