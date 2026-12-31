package com.onebuild.svn;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.BranchNamingService;
import com.onebuild.project.Project;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SvnPathsAndNamingTest {

    @Test
    void normalizesAndValidatesPaths() {
        assertEquals("/trunk", SvnPaths.normalize("trunk"));
        assertEquals("/branches/a1", SvnPaths.normalize("/branches//a1/"));
        assertEquals("/branches/a1", SvnPaths.normalize("\\branches\\a1"));
        assertEquals("/", SvnPaths.normalizeBrowse(""));
        assertEquals("/", SvnPaths.normalizeBrowse("/"));
        assertEquals("svn://host/repo/branches", SvnPaths.joinUrl("svn://host/repo/", "/branches"));
        assertEquals("svn://host/repo", SvnPaths.joinUrl("svn://host/repo", "/"));
        assertEquals("svn", SvnPaths.schemeOf("SVN://host/repo"));
        assertEquals("svn+ssh", SvnPaths.schemeOf("svn+ssh://user@host/repo"));
        assertEquals("/branches/auto_merge", SvnPaths.targetPrefixDir("/branches", "auto_merge/"));
        assertEquals("/branches/auto_merge", SvnPaths.targetPrefixDir("/branches/", "/auto_merge/"));
        assertEquals("/branches/custom", SvnPaths.targetPrefixDir("/branches", "custom"));
        assertEquals("a1", SvnPaths.leaf("/branches/a1"));
        assertTrue(SvnPaths.isSameOrUnder("/branches/a1/file.txt", "/branches/a1"));
        assertTrue(SvnPaths.isSameOrUnder("/branches/a1", "/branches/a1"));
        assertFalse(SvnPaths.isSameOrUnder("/branches/a10/file.txt", "/branches/a1"));
        assertFalse(SvnPaths.isSameOrUnder("/trunk/a.txt", "/branches/a1"));

        assertThrows(ApiException.class, () -> SvnPaths.normalize(""));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/"));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/a/../b"));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/a,b"));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/a?b"));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/a\u0001b"));
    }

    @Test
    void isSameOrUnderMatchesLegalSpecialCharsWithoutThrowing() {
        assertTrue(SvnPaths.isSameOrUnder("/branches/a1/a,b.txt", "/branches/a1"));
        assertTrue(SvnPaths.isSameOrUnder("/branches/a1/what?.txt", "/branches/a1"));
        assertTrue(SvnPaths.isSameOrUnder("\\branches\\a1\\a,b.txt", "/branches//a1/"));
        assertTrue(SvnPaths.isSameOrUnder(" branches/a1/a;b.txt ", "branches/a1"));
        assertTrue(SvnPaths.isSameOrUnder("/branches/a1/file.txt", "/"));
        assertFalse(SvnPaths.isSameOrUnder("/branches/a10/a,b.txt", "/branches/a1"));
        assertFalse(SvnPaths.isSameOrUnder("/trunk/what?.txt", "/branches/a1"));
        assertFalse(SvnPaths.isSameOrUnder(null, "/branches/a1"));
        assertFalse(SvnPaths.isSameOrUnder("/branches/a1/file.txt", null));
        // 用户输入校验保持严格，非法字符仍抛 400
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/branches/a1/a,b.txt"));
        assertThrows(ApiException.class, () -> SvnPaths.normalize("/branches/a1/what?.txt"));
    }

    @Test
    void svnTargetNamingDeterministicAndCollisionExtension() {
        AppProperties props = new AppProperties();
        props.getSvn().setBranchesRoot("/branches");
        props.getMerge().setBranchPrefix("auto_merge/");
        props.getMerge().setMaxBranchNameLength(200);
        AutoBranchRepository repo = mock(AutoBranchRepository.class);
        when(repo.findByProjectIdAndBranchName(anyLong(), anyString())).thenReturn(Optional.empty());
        BranchNamingService naming = new BranchNamingService(props, repo);

        Project project = new Project();
        project.setId(1L);
        project.setRepoType("SVN");
        project.setBaseBranch("/trunk");

        String p1 = naming.compute(project, List.of("/branches/a2", "/branches/a1"));
        String p2 = naming.compute(project, List.of("/branches/a1", "/branches/a2"));
        assertEquals(p1, p2, "目标路径应与来源顺序无关");
        assertTrue(p1.matches("^/branches/auto_merge/a1_a2_[0-9a-f]{6}$"), p1);
        String p3 = naming.compute(project, List.of("/branches/a1"));
        assertFalse(p1.substring(p1.lastIndexOf('_') + 1).equals(p3.substring(p3.lastIndexOf('_') + 1)),
                "不同来源集合应产生不同哈希");
        assertTrue(p3.matches("^/branches/auto_merge/a1_[0-9a-f]{6}$"), p3);
        assertThrows(ApiException.class, () -> naming.compute(project, List.of()));

        // 6 位碰撞时延长到 8 位
        AutoBranchRepository collisionRepo = mock(AutoBranchRepository.class);
        when(collisionRepo.findByProjectIdAndBranchName(anyLong(), anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(1);
            if (name != null && name.matches(".*_[0-9a-f]{6}$")) {
                AutoBranch other = new AutoBranch();
                other.setBaseBranch("/other-base");
                other.setSourceBranches("/branches/x");
                return Optional.of(other);
            }
            return Optional.empty();
        });
        BranchNamingService collisionNaming = new BranchNamingService(props, collisionRepo);
        String extended = collisionNaming.compute(project, List.of("/branches/a1", "/branches/a2"));
        assertTrue(extended.matches("^/branches/auto_merge/a1_a2_[0-9a-f]{8}$"), extended);
    }
}
