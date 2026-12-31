package com.onebuild.triggerrule;

import com.onebuild.project.Project;
import com.onebuild.svn.SvnChangedPath;
import com.onebuild.svn.SvnPaths;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 触发规则分支/路径匹配工具（Git PUSH 通配/来源集合；SVN 提交变更路径匹配）。 */
public final class TriggerRuleMatcher {

    private TriggerRuleMatcher() {
    }

    /**
     * 未绑定项目的规则是否允许匹配该归属项目：超管/系统（ownerId 空或 0）允许，
     * 普通管理员未绑定规则仅可匹配归属本人的项目，防止跨归属触发。
     */
    public static boolean unboundRuleAllowed(TriggerRule rule, Project project) {
        if (rule == null || rule.getOwnerId() == null || rule.getOwnerId() == 0L) {
            return true;
        }
        if (project == null) {
            return false;
        }
        long projectOwner = project.getOwnerId() == null ? 0L : project.getOwnerId();
        return rule.getOwnerId() == projectOwner;
    }

    /** 解析规则规范化来源分支/路径集合。 */
    public static List<String> sourceBranches(TriggerRule rule) {
        List<String> result = new ArrayList<>();
        if (rule == null || rule.getSourceBranches() == null || rule.getSourceBranches().isBlank()) {
            return result;
        }
        for (String part : rule.getSourceBranches().split(",")) {
            if (part != null && !part.isBlank()) {
                result.add(part.trim());
            }
        }
        return result;
    }

    /** PUSH 事件分支匹配：branchFilter 非空走通配，否则要求命中规则来源分支集合。 */
    public static boolean pushMatches(TriggerRule rule, String branch) {
        if (rule == null || branch == null) {
            return false;
        }
        String filter = rule.getBranchFilter();
        if (filter != null && !filter.isBlank()) {
            return glob(filter, branch);
        }
        return sourceBranches(rule).contains(branch);
    }

    /**
     * SVN_COMMIT 事件匹配：忽略自动目标路径前缀下的变更路径；
     * 存在变更路径同时满足来源路径条件（集合为空或等于/位于某来源路径之下）与路径过滤（空或通配命中）即命中。
     */
    public static boolean svnMatches(TriggerRule rule, List<SvnChangedPath> changedPaths,
                                     String autoTargetPrefixDir) {
        if (rule == null || changedPaths == null || changedPaths.isEmpty()
                || !TriggerEventType.SVN_COMMIT.name().equals(rule.getEventType())) {
            return false;
        }
        List<String> sources = sourceBranches(rule);
        String pathFilter = rule.getPathFilter();
        for (SvnChangedPath changed : changedPaths) {
            if (changed == null || changed.path() == null || changed.path().isBlank()) {
                continue;
            }
            String path = changed.path();
            if (autoTargetPrefixDir != null && !autoTargetPrefixDir.isBlank()
                    && SvnPaths.isSameOrUnder(path, autoTargetPrefixDir)) {
                continue;
            }
            boolean sourceOk = sources.isEmpty()
                    || sources.stream().anyMatch(source -> SvnPaths.isSameOrUnder(path, source));
            if (!sourceOk) {
                continue;
            }
            if (pathFilter != null && !pathFilter.isBlank() && !glob(pathFilter, path)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** 命中规则时首个匹配的变更路径（用于事件摘要/OB_TRIGGER_BRANCH）。 */
    public static String firstMatchedSvnPath(TriggerRule rule, List<SvnChangedPath> changedPaths,
                                             String autoTargetPrefixDir) {
        if (rule == null || changedPaths == null || changedPaths.isEmpty()) {
            return null;
        }
        List<String> sources = sourceBranches(rule);
        String pathFilter = rule.getPathFilter();
        for (SvnChangedPath changed : changedPaths) {
            if (changed == null || changed.path() == null || changed.path().isBlank()) {
                continue;
            }
            String path = changed.path();
            if (autoTargetPrefixDir != null && !autoTargetPrefixDir.isBlank()
                    && SvnPaths.isSameOrUnder(path, autoTargetPrefixDir)) {
                continue;
            }
            boolean sourceOk = sources.isEmpty()
                    || sources.stream().anyMatch(source -> SvnPaths.isSameOrUnder(path, source));
            if (!sourceOk) {
                continue;
            }
            if (pathFilter != null && !pathFilter.isBlank() && !glob(pathFilter, path)) {
                continue;
            }
            for (String source : sources) {
                if (SvnPaths.isSameOrUnder(path, source)) {
                    return source;
                }
            }
            return path;
        }
        return null;
    }

    /** 简单通配匹配：`*` 任意串、`?` 单字符；非通配模式按字面等值。 */
    public static boolean glob(String pattern, String value) {
        if (pattern == null || pattern.isBlank() || value == null) {
            return false;
        }
        if (pattern.indexOf('*') < 0 && pattern.indexOf('?') < 0) {
            return pattern.equals(value);
        }
        StringBuilder regex = new StringBuilder("^");
        for (char ch : pattern.toCharArray()) {
            if (ch == '*') regex.append(".*");
            else if (ch == '?') regex.append('.');
            else if ("\\.[]{}()+-^$|".indexOf(ch) >= 0) regex.append('\\').append(ch);
            else regex.append(ch);
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(value).matches();
    }
}
