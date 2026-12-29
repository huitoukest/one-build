package com.onebuild.cleanup;

import com.onebuild.cleanup.BranchCleanupPolicyService.EffectivePolicy;
import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.BranchCacheService;
import com.onebuild.git.GitService;
import com.onebuild.git.GitService.BranchRef;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BranchCleanupServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private ProjectRepository projectRepository;
    private GitService gitService;
    private AutoBranchRepository autoBranchRepository;
    private BranchCleanupPolicyRepository policyRepository;
    private MergeTaskRepository taskRepository;
    private ProjectLockRepository lockRepository;
    private BranchCacheService branchCache;
    private BranchCleanupPolicyService policyService;
    private BranchCleanupService service;
    private Project project;

    @BeforeEach
    void setUp() {
        projectRepository = mock(ProjectRepository.class);
        gitService = mock(GitService.class);
        autoBranchRepository = mock(AutoBranchRepository.class);
        policyRepository = mock(BranchCleanupPolicyRepository.class);
        taskRepository = mock(MergeTaskRepository.class);
        lockRepository = mock(ProjectLockRepository.class);
        branchCache = mock(BranchCacheService.class);
        AppProperties props = new AppProperties();
        project = new Project();
        project.setId(1L);
        project.setRepoType("GIT_HTTP");
        project.setBaseBranch("master");
        when(projectRepository.findById(1L)).thenReturn(Optional.of(project));
        when(gitService.isRemote(project)).thenReturn(true);
        when(gitService.currentHeadBranch(project)).thenReturn(null);
        when(autoBranchRepository.findByProjectId(anyLong())).thenReturn(List.of());
        when(taskRepository.findByStatusIn(any())).thenReturn(List.of());
        AtomicReference<ProjectLock> storedLock = new AtomicReference<>();
        when(lockRepository.findById(1L))
                .thenAnswer(invocation -> Optional.ofNullable(storedLock.get()));
        when(lockRepository.saveAndFlush(any(ProjectLock.class))).thenAnswer(invocation -> {
            ProjectLock saved = invocation.getArgument(0);
            storedLock.set(saved);
            return saved;
        });
        policyService = new BranchCleanupPolicyService(policyRepository, projectRepository, props);
        service = new BranchCleanupService(projectRepository, gitService, autoBranchRepository,
                policyService, taskRepository, lockRepository, branchCache, props);
        setOverride(30, "LAST_COMMIT", "MANUAL,DAILY,DEPLOY_AFTER,TASK_SUCCESS", 0, "", "");
    }

    private void setOverride(int days, String basis, String events, int keepLatest,
                             String include, String exclude) {
        BranchCleanupPolicy policy = new BranchCleanupPolicy();
        policy.setProjectId(1L);
        policy.setEnabled(true);
        policy.setRetentionDays(days);
        policy.setTimeBasis(basis);
        policy.setTriggerEvents(events);
        policy.setKeepLatestCount(keepLatest);
        policy.setIncludeRegex(include);
        policy.setExcludeRegex(exclude);
        when(policyRepository.findByProjectId(1L)).thenReturn(Optional.of(policy));
    }

    private static long epochDaysAgo(int days) {
        return LocalDateTime.now(ZONE).minusDays(days).atZone(ZONE).toEpochSecond();
    }

    private static AutoBranch record(String branch, LocalDateTime lastUsed, LocalDateTime created) {
        AutoBranch record = new AutoBranch();
        record.setProjectId(1L);
        record.setBranchName(branch);
        record.setLastUsedAt(lastUsed);
        record.setCreatedAt(created);
        record.setDeleted(false);
        return record;
    }

    private static CleanupRunResult.Candidate candidate(CleanupRunResult result, String branch) {
        return result.candidates().stream()
                .filter(c -> c.branch().equals(branch))
                .findFirst().orElseThrow();
    }

    @Test
    void dryRunProtectsBaseAndNonMatchingAndAppliesExpiry() {
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("master", epochDaysAgo(90), "a"),
                new BranchRef("auto_merge/old", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/recent", epochDaysAgo(5), "a"),
                new BranchRef("feature/other", epochDaysAgo(90), "a")));

        CleanupRunResult result = service.dryRun(1L, "MANUAL");
        assertEquals(true, result.dryRun());
        assertEquals("MANUAL", result.triggerEvent());
        assertEquals(4, result.scanned());
        assertEquals("protected-base", candidate(result, "master").reason());
        assertEquals("expired", candidate(result, "auto_merge/old").reason());
        assertEquals("DELETE", candidate(result, "auto_merge/old").action());
        assertEquals("not-expired", candidate(result, "auto_merge/recent").reason());
        assertEquals("not-matched", candidate(result, "feature/other").reason());
        assertTrue(result.deleted().isEmpty());
        verify(gitService, never()).deleteRemoteBranch(any(), anyString());
        verify(gitService, never()).listAllRefs(any());
        verify(lockRepository, never()).saveAndFlush(any());
    }

    @Test
    void excludeRegexAndHeadAndRunningTaskAreProtected() {
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("auto_merge/excluded", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/running", epochDaysAgo(60), "a")));
        when(gitService.currentHeadBranch(project)).thenReturn("auto_merge/excluded");
        MergeTask running = new MergeTask();
        running.setProjectId(1L);
        running.setAutoBranch("auto_merge/running");
        when(taskRepository.findByStatusIn(CleanupStatuses.NON_TERMINAL)).thenReturn(List.of(running));
        setOverride(30, "LAST_COMMIT", "MANUAL", 0, "", "excluded");

        CleanupRunResult result = service.dryRun(1L, "MANUAL");
        assertEquals("protected-head", candidate(result, "auto_merge/excluded").reason());
        assertEquals("protected-running-task", candidate(result, "auto_merge/running").reason());
    }

    @Test
    void lastUsedBasisAndKeepLatest() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("auto_merge/b1", epochDaysAgo(90), "a"),
                new BranchRef("auto_merge/b2", epochDaysAgo(90), "a"),
                new BranchRef("auto_merge/b3", epochDaysAgo(90), "a")));
        when(autoBranchRepository.findByProjectId(1L)).thenReturn(List.of(
                record("auto_merge/b1", now.minusDays(50), now.minusDays(90)),
                record("auto_merge/b2", now.minusDays(40), now.minusDays(90))));
        setOverride(30, "LAST_USED", "MANUAL", 1, "", "");

        CleanupRunResult result = service.dryRun(1L, "MANUAL");
        assertEquals("missing-record", candidate(result, "auto_merge/b3").reason());
        assertEquals("keep-latest", candidate(result, "auto_merge/b2").reason());
        assertEquals("DELETE", candidate(result, "auto_merge/b1").action());
        assertEquals("expired", candidate(result, "auto_merge/b1").reason());
    }

    @Test
    void lastCommitOrLastUsedFallsBackToCommitTimeWithoutRecord() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("auto_merge/no-record", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/recent-used", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/recent-commit", epochDaysAgo(5), "a"),
                new BranchRef("auto_merge/recent-created", epochDaysAgo(60), "a")));
        when(autoBranchRepository.findByProjectId(1L)).thenReturn(List.of(
                record("auto_merge/recent-used", now.minusDays(10), now.minusDays(90)),
                record("auto_merge/recent-commit", now.minusDays(10), now.minusDays(90)),
                record("auto_merge/recent-created", null, now.minusDays(10))));
        setOverride(30, "LAST_COMMIT_OR_LAST_USED", "MANUAL", 0, "", "");

        CleanupRunResult result = service.dryRun(1L, "MANUAL");
        assertEquals("expired", candidate(result, "auto_merge/no-record").reason(),
                "没有 auto_branch 记录时以提交时间判定");
        assertEquals("DELETE", candidate(result, "auto_merge/no-record").action());
        assertEquals("not-expired", candidate(result, "auto_merge/recent-used").reason());
        assertEquals("not-expired", candidate(result, "auto_merge/recent-commit").reason(),
                "提交时间较新而 lastUsedAt 较旧时取较晚者");
        assertEquals("not-expired", candidate(result, "auto_merge/recent-created").reason(),
                "lastUsedAt 为空时以合并记录创建时间参与比较");
    }

    @Test
    void actualRunDeletesMarksRecordAndInvalidatesCacheWithFailureIsolation() {
        when(gitService.listAllRefs(project)).thenReturn(List.of(
                new BranchRef("auto_merge/ok", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/bad", epochDaysAgo(61), "a")));
        AutoBranch ok = record("auto_merge/ok", null, null);
        AutoBranch bad = record("auto_merge/bad", null, null);
        when(autoBranchRepository.findByProjectId(1L)).thenReturn(List.of(ok, bad));
        doThrow(ApiException.badRequest("删除远程分支失败: remote rejected"))
                .when(gitService).deleteRemoteBranch(project, "auto_merge/bad");

        CleanupRunResult result = service.run(1L, false, "MANUAL");
        assertEquals(false, result.dryRun());
        assertEquals(1, result.deleted().size());
        assertEquals("auto_merge/ok", result.deleted().get(0).branch());
        assertEquals(1, result.failed().size());
        assertEquals("auto_merge/bad", result.failed().get(0).branch());
        assertEquals(true, ok.getDeleted());
        assertEquals(false, bad.getDeleted());
        verify(autoBranchRepository).save(ok);
        verify(branchCache).invalidate(1L);
        verify(lockRepository).delete(any(ProjectLock.class));
    }

    @Test
    void manualActualRunBusyReturnsConflict() {
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(1L);
        lock.setTaskId(42L);
        when(lockRepository.findById(1L)).thenReturn(Optional.of(lock));
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("auto_merge/old", epochDaysAgo(60), "a")));

        ApiException ex = assertThrows(ApiException.class, () -> service.run(1L, false, "MANUAL"));
        assertEquals("PROJECT_BUSY", ex.getCode());
        assertEquals(1, service.dryRun(1L, "MANUAL").scanned());
    }

    @Test
    void taskHooksReuseLockProtectCurrentBranchAndDeduplicateEvents() {
        MergeTask task = new MergeTask();
        task.setId(55L);
        task.setProjectId(1L);
        task.setTaskType("TRIGGER");
        task.setAutoBranch("auto_merge/current");
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(1L);
        lock.setTaskId(55L);
        when(lockRepository.findById(1L)).thenReturn(Optional.of(lock));
        when(gitService.listAllRefs(project)).thenReturn(List.of(
                new BranchRef("auto_merge/current", epochDaysAgo(60), "a"),
                new BranchRef("auto_merge/expired", epochDaysAgo(60), "a")));

        CleanupRunResult result = service.runWithTaskLock(project, task, "DEPLOY_AFTER", "TASK_SUCCESS");
        assertEquals(2, result.scanned());
        assertEquals("protected-current", candidate(result, "auto_merge/current").reason());
        assertEquals("expired", candidate(result, "auto_merge/expired").reason());
        assertEquals(1, result.deleted().size());
        verify(gitService, times(1)).listAllRefs(project);
        verify(lockRepository, never()).saveAndFlush(any());
        verify(lockRepository, never()).delete(any(ProjectLock.class));
    }

    @Test
    void evaluateUsesProvidedPolicyWithoutRepositories() {
        EffectivePolicy policy = policyService.validate(true, 10, "CREATED_AT",
                "", "skip", "MANUAL", 0);
        when(gitService.listAllRefsReadOnly(project)).thenReturn(List.of(
                new BranchRef("auto_merge/one", epochDaysAgo(1), "a"),
                new BranchRef("auto_merge/two", epochDaysAgo(20), "a"),
                new BranchRef("auto_merge/skip-me", epochDaysAgo(20), "a")));
        when(autoBranchRepository.findByProjectId(1L)).thenReturn(List.of(
                record("auto_merge/one", null, LocalDateTime.now(ZONE).minusDays(5)),
                record("auto_merge/two", null, LocalDateTime.now(ZONE).minusDays(20))));
        CleanupRunResult result = service.evaluate(project, policy, "MANUAL", null, null, true).result();
        assertEquals("not-expired", candidate(result, "auto_merge/one").reason());
        assertEquals("expired", candidate(result, "auto_merge/two").reason());
        assertEquals("excluded-regex", candidate(result, "auto_merge/skip-me").reason());
    }
}
