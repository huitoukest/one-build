package com.onebuild.triggerrule;

import com.onebuild.svn.SvnChangedPath;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TriggerRuleMatcherSvnTest {

    private TriggerRule rule(String sources, String pathFilter) {
        TriggerRule rule = new TriggerRule();
        rule.setEventType("SVN_COMMIT");
        rule.setSourceBranches(sources);
        rule.setPathFilter(pathFilter);
        return rule;
    }

    @Test
    void matchesBySourcePathPrefixAndPathFilter() {
        TriggerRule r = rule("/branches/a1", null);
        assertTrue(TriggerRuleMatcher.svnMatches(r,
                List.of(new SvnChangedPath("/branches/a1/src/x.java", "M", "file")), "/branches/auto_merge"));
        assertTrue(TriggerRuleMatcher.svnMatches(r,
                List.of(new SvnChangedPath("/branches/a1", "M", "dir")), "/branches/auto_merge"));
        assertFalse(TriggerRuleMatcher.svnMatches(r,
                List.of(new SvnChangedPath("/branches/a10/x.java", "M", "file")), "/branches/auto_merge"));
        assertFalse(TriggerRuleMatcher.svnMatches(r,
                List.of(new SvnChangedPath("/trunk/x.java", "M", "file")), "/branches/auto_merge"));

        TriggerRule filtered = rule("/branches/a1", "*.md");
        assertFalse(TriggerRuleMatcher.svnMatches(filtered,
                List.of(new SvnChangedPath("/branches/a1/x.txt", "M", "file")), "/branches/auto_merge"));
        assertTrue(TriggerRuleMatcher.svnMatches(filtered,
                List.of(new SvnChangedPath("/branches/a1/docs/x.md", "A", "file")), "/branches/auto_merge"));
        assertEquals("/branches/a1", TriggerRuleMatcher.firstMatchedSvnPath(filtered,
                List.of(new SvnChangedPath("/branches/a1/docs/x.md", "A", "file")), "/branches/auto_merge"));
    }

    @Test
    void ignoresAutoTargetPrefixAndSupportsPathFilterOnlyRule() {
        TriggerRule auto = rule("/branches/auto_merge", null);
        assertFalse(TriggerRuleMatcher.svnMatches(auto,
                List.of(new SvnChangedPath("/branches/auto_merge/a1_a2_abcd", "A", "dir")),
                "/branches/auto_merge"));
        // 同时修改自动路径和普通路径时仍按普通路径匹配/忽略自动路径
        TriggerRule a1 = rule("/branches/a1", null);
        assertTrue(TriggerRuleMatcher.svnMatches(a1,
                List.of(new SvnChangedPath("/branches/auto_merge/a1_abcd/x", "A", "file"),
                        new SvnChangedPath("/branches/a1/x", "M", "file")), "/branches/auto_merge"));

        // 无来源路径、仅 pathFilter 规则
        TriggerRule filterOnly = rule(null, "/branches/a2/*.java");
        assertTrue(TriggerRuleMatcher.svnMatches(filterOnly,
                List.of(new SvnChangedPath("/branches/a2/src/Main.java", "M", "file")), "/branches/auto_merge"));
        assertFalse(TriggerRuleMatcher.svnMatches(filterOnly,
                List.of(new SvnChangedPath("/branches/a2/src/Main.txt", "M", "file")), "/branches/auto_merge"));
        // 问号单字符通配
        TriggerRule q = rule(null, "/branches/a?/x");
        assertTrue(TriggerRuleMatcher.svnMatches(q,
                List.of(new SvnChangedPath("/branches/a1/x", "A", "file")), "/branches/auto_merge"));
        assertFalse(TriggerRuleMatcher.svnMatches(q,
                List.of(new SvnChangedPath("/branches/a12/x", "A", "file")), "/branches/auto_merge"));
    }
}
