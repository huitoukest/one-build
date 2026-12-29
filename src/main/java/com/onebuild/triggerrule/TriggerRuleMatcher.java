package com.onebuild.triggerrule;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 触发规则分支匹配工具：PUSH 优先使用 branchFilter 通配，未配置时按来源分支集合精确匹配。 */
public final class TriggerRuleMatcher {

    private TriggerRuleMatcher() {
    }

    /** 解析规则规范化来源分支集合。 */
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
