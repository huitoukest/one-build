package com.onebuild.svn;

import com.onebuild.common.ApiException;

/**
 * SVN 路径与 URL 规范化工具（Sprint 2.6）。
 *
 * <p>SVN 路径统一为仓库根相对路径，带前导 {@code /}（如 {@code /trunk}、{@code /branches/a1}）；
 * 禁止空路径（浏览根除外）、{@code .}/{@code ..} 段、控制字符、逗号（避免 source_branches 序列化冲突）
 * 与 Windows/URL 敏感字符。</p>
 */
public final class SvnPaths {

    private static final String ILLEGAL_CHARS = "<>:\"|?*,;\\";

    private SvnPaths() {
    }

    /** 规范化用户输入的 SVN 路径（不允许根路径 /）；非法抛 400。 */
    public static String normalize(String raw) {
        String value = normalizeBrowse(raw);
        if ("/".equals(value)) {
            throw ApiException.badRequest("SVN 路径不能为仓库根路径");
        }
        return value;
    }

    /** 规范化浏览路径：空白/空串/null → "/"；其余同 normalize 格式。 */
    public static String normalizeBrowse(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/";
        }
        String value = raw.trim().replace('\\', '/');
        while (value.contains("//")) {
            value = value.replace("//", "/");
        }
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if ("/".equals(value)) {
            return "/";
        }
        if (value.length() > 512) {
            throw ApiException.badRequest("SVN 路径长度不能超过 512 字符");
        }
        for (String segment : value.substring(1).split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw ApiException.badRequest("SVN 路径非法: " + raw);
            }
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || ILLEGAL_CHARS.indexOf(c) >= 0) {
                throw ApiException.badRequest("SVN 路径包含非法字符: " + raw);
            }
        }
        return value;
    }

    /** 拼接仓库根 URL 与仓库根相对路径（路径可为 /）。 */
    public static String joinUrl(String repoUrl, String repoPath) {
        if (repoUrl == null || repoUrl.isBlank()) {
            throw ApiException.badRequest("SVN 仓库地址不能为空");
        }
        String base = repoUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String path = normalizeBrowse(repoPath);
        if ("/".equals(path)) {
            return base;
        }
        return base + path;
    }

    /** 规范化仓库地址（去首尾空白与末尾 /）。 */
    public static String normalizeRepoUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("SVN 仓库地址不能为空");
        }
        String value = raw.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** 协议名（小写，如 svn / svn+ssh / http / https / file）。 */
    public static String schemeOf(String repoUrl) {
        if (repoUrl == null) {
            return "";
        }
        int idx = repoUrl.indexOf("://");
        if (idx <= 0) {
            return "";
        }
        return repoUrl.substring(0, idx).toLowerCase(java.util.Locale.ROOT);
    }

    public static String leaf(String path) {
        String normalized = normalizeBrowse(path);
        if ("/".equals(normalized)) {
            return "root";
        }
        int idx = normalized.lastIndexOf('/');
        return idx >= 0 ? normalized.substring(idx + 1) : normalized;
    }

    /** changedPath 是否等于 sourcePath 或位于其下（路径前缀按段边界）。 */
    public static boolean isSameOrUnder(String changedPath, String sourcePath) {
        if (changedPath == null || sourcePath == null) {
            return false;
        }
        String changed = looseComparePath(changedPath);
        String source = looseComparePath(sourcePath);
        if ("/".equals(source)) {
            return true;
        }
        return changed.equals(source) || changed.startsWith(source + "/");
    }

    /**
     * 宽松比较用规范化：仅做格式归一（trim、反斜杠、压缩斜杠、前导/末尾斜杠），
     * 不做非法字符校验、不抛异常；合法 SVN 路径包含 , ? ; 等字符时仍可正确匹配。
     */
    private static String looseComparePath(String raw) {
        String value = raw.trim().replace('\\', '/');
        while (value.contains("//")) {
            value = value.replace("//", "/");
        }
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** 规范化 branches-root（默认 /branches）。 */
    public static String normalizeBranchesRoot(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/branches";
        }
        return normalize(raw);
    }

    /** 目标路径前缀目录（如 /branches/auto_merge），去掉 branch-prefix 末尾斜杠。 */
    public static String targetPrefixDir(String branchesRoot, String branchPrefix) {
        String root = normalizeBranchesRoot(branchesRoot);
        String prefix = branchPrefix == null ? "" : branchPrefix.trim();
        while (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        if (prefix.isEmpty()) {
            return root;
        }
        return root + "/" + prefix;
    }
}
