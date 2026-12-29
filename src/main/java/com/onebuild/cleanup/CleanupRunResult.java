package com.onebuild.cleanup;

import java.util.List;

/** 清理执行/dry-run 结果（JSON 友好，时间统一 yyyy-MM-dd HH:mm:ss 字符串）。 */
public record CleanupRunResult(
        boolean dryRun,
        String triggerEvent,
        int scanned,
        List<Candidate> candidates,
        List<DeletedBranch> deleted,
        List<SkippedBranch> skipped,
        List<DeletedBranch> failed) {

    public record Candidate(String branch, String commitTime, String lastUsedAt, String createdAt,
                            long ageDays, boolean eligible, String action, String reason) {
    }

    public record DeletedBranch(String branch, String message) {
    }

    public record SkippedBranch(String branch, String reason) {
    }

    public static CleanupRunResult empty(String triggerEvent, boolean dryRun) {
        return new CleanupRunResult(dryRun, triggerEvent, 0, List.of(), List.of(), List.of(), List.of());
    }
}
