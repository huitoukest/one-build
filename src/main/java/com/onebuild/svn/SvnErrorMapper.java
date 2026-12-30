package com.onebuild.svn;

import com.onebuild.common.Masking;
import com.onebuild.common.SecretScrubber;
import com.onebuild.git.GitResult;

import java.util.List;

/** SVN 失败分类与脱敏：不输出密码/私钥/令牌，映射为可操作提示。 */
public final class SvnErrorMapper {

    private static final String AUTH_FAILED =
            "SVN 认证失败：请检查凭证类型、用户名/密码或 SSH_KEY 与仓库权限";
    private static final String NETWORK =
            "无法连接 SVN 仓库（网络/超时）：请检查仓库地址与网络可达性";
    private static final String REPO_NOT_FOUND =
            "SVN 仓库或路径不存在/无权访问：请检查仓库地址、路径与凭证权限";
    private static final String WC_LOCKED =
            "SVN 工作副本被锁定：请先执行 svn cleanup 或重新部署";
    private static final String OUT_OF_DATE =
            "SVN 提交被拒绝（工作副本过时/冲突/钩子拒绝）：请重试或检查仓库权限与钩子";
    private static final String CONFLICT =
            "SVN 操作出现冲突：已回退未提交合并，请检查冲突文件后重试";
    private static final String CANCELLED = "svn 操作已取消";

    private SvnErrorMapper() {
    }

    public static String scrub(String text, List<String> secrets) {
        return SecretScrubber.scrub(text, secrets);
    }

    public static String describe(GitResult result, List<String> secrets, String context) {
        String raw = result == null ? "" : result.output();
        return describe(raw, result == null ? -1 : result.exitCode(), secrets, context);
    }

    public static String describe(String raw, int exitCode, List<String> secrets, String context) {
        String clean = scrub(raw, secrets);
        String lower = clean == null ? "" : clean.toLowerCase();
        String classified = classify(lower);
        if (classified != null) {
            return classified;
        }
        String label = context == null || context.isBlank() ? "svn 操作失败" : context;
        String summary = clean == null ? "" : clean.strip();
        if (summary.length() > 300) {
            summary = summary.substring(0, 300);
        }
        return label + "（退出码 " + exitCode + "）：" + Masking.mask(summary);
    }

    private static String classify(String lower) {
        if (containsAny(lower, "[已取消]")) {
            return CANCELLED;
        }
        if (containsAny(lower, "authentication failed", "authorization failed", "e170001",
                "username or password", "password is incorrect", "no such user",
                "permission denied (publickey)", "host key verification failed",
                "remote host identification has changed", "no such identity")) {
            return AUTH_FAILED;
        }
        if (containsAny(lower, "could not resolve host", "connection timed out", "connection refused",
                "unable to connect to a repository", "e170013", "e730061", "timed out", "[命令超时]")) {
            return NETWORK;
        }
        if (containsAny(lower, "working copy locked", "run 'svn cleanup'", "e155004")) {
            return WC_LOCKED;
        }
        if (containsAny(lower, "out of date", "e160028", "e155011", "e170004", "pre-commit hook",
                "hook declined", "e165001", "file or directory is out of date")) {
            return OUT_OF_DATE;
        }
        if (containsAny(lower, "conflict", "e195012")) {
            return CONFLICT;
        }
        if (containsAny(lower, "w160013", "e160013", "e200009", "path not found",
                "does not exist", "not found", "e170000")) {
            return REPO_NOT_FOUND;
        }
        return null;
    }

    private static boolean containsAny(String lower, String... needles) {
        for (String needle : needles) {
            if (lower.contains(needle.toLowerCase())) {
                return true;
            }
        }
        return false;
    }
}
