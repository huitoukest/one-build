package com.onebuild.git;

import com.onebuild.common.SecretScrubber;

import java.util.List;

/**
 * Git 失败分类与脱敏：把命令输出映射为可操作、且不含秘密的提示。
 *
 * <p>固定 {@code LC_ALL=C} 使 git 输出为稳定英文，分类按标准输出匹配；匹配前先做精确擦除，
 * 分类后再截断摘要，避免把凭据原文带进任务错误或 API 响应。
 */
public final class GitErrorMapper {

    private static final String HTTPS_AUTH =
            "远程认证失败：请检查凭证类型、账号/令牌与仓库权限";
    private static final String SSH_AUTH =
            "SSH 认证失败或主机密钥校验失败：请检查 SSH_KEY 凭证与 known_hosts 策略";
    private static final String NETWORK =
            "无法连接远程仓库（网络/超时）：请检查地址与网络可达性";
    private static final String PUSH_REJECTED = "推送被拒绝";
    private static final String REPO_NOT_FOUND = "仓库不存在或无权访问：请检查仓库地址与凭证权限";
    private static final String CANCELLED = "git 操作已取消";

    private GitErrorMapper() {
    }

    /**
     * 生成面向用户的失败描述。
     *
     * @param result 命令结果，可为 null
     * @param repoType 仓库类型（FILE_PATH/GIT_HTTP/GIT_SSH），可为 null
     * @param secrets 已知秘密原文，可为 null
     * @param context 调用点标签（如“克隆仓库失败”），可为 null
     * @return 已分类且脱敏的描述
     */
    public static String describe(GitResult result, String repoType,
                                  List<String> secrets, String context) {
        String raw = result == null ? "" : result.output();
        String clean = scrub(raw, secrets);
        String lower = clean.toLowerCase();
        int exitCode = result == null ? -1 : result.exitCode();

        String classified = classify(lower, repoType);
        if (classified != null) {
            return classified;
        }
        String label = context == null || context.isBlank() ? "git 操作失败" : context;
        String summary = clean == null ? "" : clean.strip();
        if (summary.length() > 300) {
            summary = summary.substring(0, 300);
        }
        return label + "（退出码 " + exitCode + "）：" + summary;
    }

    /** 仅做脱敏（精确替换 + 通用正则 + 截断），供日志/合并输出复用。 */
    public static String scrub(String text, List<String> secrets) {
        return SecretScrubber.scrub(text, secrets);
    }

    /** strip + 截断到 500 字符（与 GitService 旧 trim 一致）。 */
    public static String trim(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    private static String classify(String lower, String repoType) {
        if (containsAny(lower,
                "permission denied (publickey)", "host key verification failed",
                "remote host identification has changed", "no such identity",
                "could not open a connection to your authentication agent")) {
            return SSH_AUTH;
        }
        if (containsAny(lower,
                "authentication failed", "could not read username", "http basic: access denied",
                "returned error: 401", "returned error: 403", "invalid username or password",
                "terminal prompts disabled")) {
            if ("GIT_SSH".equalsIgnoreCase(String.valueOf(repoType))) {
                return SSH_AUTH;
            }
            return HTTPS_AUTH;
        }
        if (containsAny(lower, "pre-receive hook declined", "[remote rejected]",
                "protected branch", "non-fast-forward", "failed to push some refs",
                "denycurrentbranch")) {
            return PUSH_REJECTED;
        }
        if (containsAny(lower, "could not resolve host", "connection timed out",
                "connection refused", "failed to connect", "[命令超时]", "timed out")) {
            return NETWORK;
        }
        if (containsAny(lower, "repository not found", "not found", "404")) {
            return REPO_NOT_FOUND;
        }
        if (containsAny(lower, "[已取消]")) {
            return CANCELLED;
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
