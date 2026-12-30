package com.onebuild.cleanup;

import com.onebuild.config.AppProperties;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.BranchCacheService;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.repo.RepoProvider;
import com.onebuild.repo.RepoProviderRegistry;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLockRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SVN 自动目标路径清理：默认包含前缀由 SVN 目标前缀派生、provider 列举/删除、dry-run 只读、保护基准路径。 */
class SvnCleanupIntegrationTest {

    @Test
    void svnDefaultPolicyDerivesTargetPrefix() {
        AppProperties props = new AppProperties();
        props.getSvn().setBranchesRoot("/branches");
        props.getMerge().setBranchPrefix("auto_merge/");
        BranchCleanupPolicyRepository policyRepo = mock(BranchCleanupPolicyRepository.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(policyRepo.findByProjectId(anyLong())).thenReturn(Optional.empty());
        BranchCleanupPolicyService service = new BranchCleanupPolicyService(policyRepo, projectRepo, props);

        Project svn = project(1L, RepoType.SVN, "/trunk");
        when(projectRepo.findById(1L)).thenReturn(Optional.of(svn));
        BranchCleanupPolicyService.EffectivePolicy svnPolicy = service.resolve(svn);
        assertEquals("^\\Q/branches/auto_merge/\\E.*", svnPolicy.effectiveIncludeRegex());
        assertTrue(svnPolicy.matchesInclude("/branches/auto_merge/a1_a2_abcdef"));
        assertFalse(svnPolicy.matchesInclude("/branches/feature/a1"));
        assertFalse(svnPolicy.matchesInclude("/trunk"));
        // HTTP 查询有效策略也按项目类型派生（SVN 不应显示 Git 默认 auto_merge/ 正则）
        Object effective = service.getPolicy(1L).get("effectiveIncludeRegex");
        assertEquals("^\\Q/branches/auto_merge/\\E.*", effective);

        Project git = project(2L, RepoType.GIT_HTTP, "master");
        BranchCleanupPolicyService.EffectivePolicy gitPolicy = service.resolve(git);
        assertEquals("^\\Qauto_merge/\\E.*", gitPolicy.effectiveIncludeRegex());
        assertTrue(gitPolicy.matchesInclude("auto_merge/a1_a2_abcdef"));
    }

    @Test
    void evaluatesSvnTargetsViaProviderAndDryRunDoesNotDelete() {
        AppProperties props = new AppProperties();
        props.getCleanup().setKeepLatestCount(0);
        props.getCleanup().setRetentionDays(30);
        props.getSvn().setBranchesRoot("/branches");
        props.getMerge().setBranchPrefix("auto_merge/");
        Project svn = project(10L, RepoType.SVN, "/trunk");

        long oldEpoch = Instant.now().minus(45, ChronoUnit.DAYS).getEpochSecond();
        long newEpoch = Instant.now().minus(2, ChronoUnit.DAYS).getEpochSecond();
        GitService.BranchRef oldTarget = new GitService.BranchRef("/branches/auto_merge/old_abcdef", oldEpoch, "alice");
        GitService.BranchRef newTarget = new GitService.BranchRef("/branches/auto_merge/new_abcdef", newEpoch, "bob");
        GitService.BranchRef feature = new GitService.BranchRef("/branches/feature/x", oldEpoch, "alice");

        RepoProvider provider = mock(RepoProvider.class);
        when(provider.listTargetRefs(eq(svn), eq(true))).thenReturn(List.of(oldTarget, newTarget, feature));
        when(provider.currentHeadBranch(svn)).thenReturn(null);
        RepoProviderRegistry registry = mock(RepoProviderRegistry.class);
        when(registry.forProject(svn)).thenReturn(provider);

        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findById(10L)).thenReturn(Optional.of(svn));
        AutoBranchRepository autoBranchRepo = mock(AutoBranchRepository.class);
        when(autoBranchRepo.findByProjectId(10L)).thenReturn(List.of());
        BranchCleanupPolicyService policyService = new BranchCleanupPolicyService(
                mock(BranchCleanupPolicyRepository.class), projectRepo, props);
        MergeTaskRepository taskRepo = mock(MergeTaskRepository.class);
        when(taskRepo.findByStatusIn(any())).thenReturn(List.of());
        ProjectLockRepository lockRepo = mock(ProjectLockRepository.class);
        java.util.concurrent.atomic.AtomicReference<com.onebuild.task.ProjectLock> lockRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(lockRepo.findById(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(lockRef.get()));
        BranchCacheService cache = mock(BranchCacheService.class);

        BranchCleanupService cleanup = new BranchCleanupService(projectRepo, mock(GitService.class),
                autoBranchRepo, policyService, taskRepo, lockRepo, cache, props, null, null, registry);

        CleanupRunResult dry = cleanup.dryRun(10L, "MANUAL");
        assertTrue(dry.dryRun());
        assertEquals(3, dry.scanned());
        assertTrue(dry.deleted().isEmpty(), "dry-run 不实际删除: " + dry.deleted());
        CleanupRunResult.Candidate oldCandidate = dry.candidates().stream()
                .filter(c -> c.branch().equals("/branches/auto_merge/old_abcdef")).findFirst().orElseThrow();
        assertEquals("DELETE", oldCandidate.action());
        CleanupRunResult.Candidate newCandidate = dry.candidates().stream()
                .filter(c -> c.branch().equals("/branches/auto_merge/new_abcdef")).findFirst().orElseThrow();
        assertEquals("not-expired", newCandidate.reason());
        CleanupRunResult.Candidate featureCandidate = dry.candidates().stream()
                .filter(c -> c.branch().equals("/branches/feature/x")).findFirst().orElseThrow();
        assertEquals("not-matched", featureCandidate.reason());
        verify(provider, never()).deleteTarget(any(), any());

        // 实际执行：通过 provider 删除，加系统锁并写回 auto_branch（这里无记录）
        when(provider.listTargetRefs(eq(svn), eq(false))).thenReturn(List.of(oldTarget, newTarget, feature));
        when(lockRepo.saveAndFlush(any())).thenAnswer(inv -> {
            Object lock = inv.getArgument(0);
            if (lock instanceof com.onebuild.task.ProjectLock pl) {
                lockRef.set(pl);
            }
            return lock;
        });
        CleanupRunResult run = cleanup.runManual(10L, false, "MANUAL");
        assertFalse(run.dryRun());
        assertEquals(1, run.deleted().size());
        verify(provider, times(1)).deleteTarget(svn, "/branches/auto_merge/old_abcdef");
        verify(provider, never()).deleteTarget(svn, "/branches/auto_merge/new_abcdef");
        verify(lockRepo, times(1)).delete(any());
    }

    @Test
    void protectsBasePathAndRunningTaskTarget() {
        AppProperties props = new AppProperties();
        props.getCleanup().setKeepLatestCount(0);
        Project svn = project(11L, RepoType.SVN, "/trunk");
        long oldEpoch = Instant.now().minus(60, ChronoUnit.DAYS).getEpochSecond();
        GitService.BranchRef base = new GitService.BranchRef("/trunk", oldEpoch, "a");
        GitService.BranchRef current = new GitService.BranchRef("/branches/auto_merge/curr_abcdef", oldEpoch, "a");
        GitService.BranchRef running = new GitService.BranchRef("/branches/auto_merge/run_abcdef", oldEpoch, "a");

        RepoProvider provider = mock(RepoProvider.class);
        when(provider.listTargetRefs(eq(svn), eq(true))).thenReturn(List.of(base, current, running));
        when(provider.currentHeadBranch(svn)).thenReturn(null);
        RepoProviderRegistry registry = mock(RepoProviderRegistry.class);
        when(registry.forProject(svn)).thenReturn(provider);

        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findById(11L)).thenReturn(Optional.of(svn));
        AutoBranchRepository autoBranchRepo = mock(AutoBranchRepository.class);
        when(autoBranchRepo.findByProjectId(11L)).thenReturn(List.of());
        BranchCleanupPolicyService policyService = new BranchCleanupPolicyService(
                mock(BranchCleanupPolicyRepository.class), projectRepo, props);
        MergeTaskRepository taskRepo = mock(MergeTaskRepository.class);
        MergeTask rt = new MergeTask();
        rt.setProjectId(11L);
        rt.setAutoBranch("/branches/auto_merge/run_abcdef");
        rt.setTaskType("TRIGGER");
        rt.setStatus("MERGING");
        when(taskRepo.findByStatusIn(any())).thenReturn(List.of(rt));
        when(taskRepo.findById(999L)).thenReturn(Optional.of(rt));
        ProjectLockRepository lockRepo = mock(ProjectLockRepository.class);
        BranchCacheService cache = mock(BranchCacheService.class);

        BranchCleanupService cleanup = new BranchCleanupService(projectRepo, mock(GitService.class),
                autoBranchRepo, policyService, taskRepo, lockRepo, cache, props, null, null, registry);
        CleanupRunResult dry = cleanup.dryRun(11L, "MANUAL");
        assertEquals("protected-base", reasonOf(dry, "/trunk"));
        assertEquals("protected-running-task", reasonOf(dry, "/branches/auto_merge/run_abcdef"));
        // currentAutoBranch 由 evaluate 传入 null；base/running 仍受保护
        assertEquals("expired", reasonOf(dry, "/branches/auto_merge/curr_abcdef"));
    }

    private static String reasonOf(CleanupRunResult result, String branch) {
        return result.candidates().stream().filter(c -> c.branch().equals(branch))
                .map(CleanupRunResult.Candidate::reason).findFirst().orElse("missing");
    }

    private static Project project(long id, RepoType type, String base) {
        Project p = new Project();
        p.setId(id);
        p.setName("p" + id);
        p.setRepoType(type.name());
        p.setBaseBranch(base);
        p.setRepoUrl(type == RepoType.SVN ? "svn://svn.example.test/repo" : "https://git.example.test/p");
        p.setEnabled(true);
        p.setAutoPush(true);
        return p;
    }
}
