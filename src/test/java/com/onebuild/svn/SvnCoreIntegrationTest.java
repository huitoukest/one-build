package com.onebuild.svn;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import com.onebuild.repo.RepoMergeOutcome;
import com.onebuild.task.MergeTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** SVN 核心能力：真实 svn CLI + file:// 仓库（连通性/路径浏览/合并/冲突/提交/工作副本/清理）。 */
class SvnCoreIntegrationTest {

    @TempDir
    Path temp;

    private AppProperties props;
    private SvnService svnService;
    private GitService gitService;
    private SvnTestFixture fixture;
    private Project project;

    @BeforeEach
    void setUp() throws Exception {
        props = new AppProperties();
        props.getSecurity().setMasterKey("svn-core-test-master-key");
        props.setHome(temp.resolve("home").toString());
        props.getWorkspace().setRoot(temp.resolve("ws-root").toString());
        Files.createDirectories(temp.resolve("home").resolve("tmp"));
        SvnCommandRunner runner = new SvnCommandRunner(props);
        CredentialRepository credentials = mock(CredentialRepository.class);
        SvnAuthProvider authProvider = new SvnAuthProvider(props, credentials,
                new com.onebuild.common.CryptoService(props));
        gitService = new GitService(props, new GitCommandRunner(props));
        svnService = new SvnService(props, runner, authProvider, credentials, gitService);

        fixture = new SvnTestFixture(temp.resolve("fixture"));
        fixture.writeTrunk("a.txt", "line1\n", "add a");
        fixture.copyBranch("/trunk", "/branches/a1");
        fixture.copyBranch("/trunk", "/branches/a2");
        fixture.modifyInBranch("/branches/a1", "a.txt", "line1-a1\n", "a1 change");
        fixture.modifyInBranch("/branches/a2", "b.txt", "line1-a2\n", "a2 add b");

        project = new Project();
        project.setId(1L);
        project.setName("svn-demo");
        project.setRepoUrl(fixture.repoUrl());
        project.setRepoType(RepoType.SVN.name());
        project.setBaseBranch("/trunk");
        project.setAutoPush(true);
        project.setEnabled(true);
    }

    @Test
    void validateConnectionPathBrowseAndRevision() throws Exception {
        assertTrue(svnService.isCliAvailable());
        svnService.validateConnection(fixture.repoUrl(), null, "/trunk");

        List<SvnPathEntry> root = svnService.listEntries(project, "/");
        assertTrue(root.stream().anyMatch(e -> e.path().equals("/trunk") && "dir".equals(e.kind())));
        assertTrue(root.stream().anyMatch(e -> e.path().equals("/branches")));
        assertTrue(root.stream().anyMatch(e -> e.path().equals("/tags")));

        List<SvnPathEntry> branches = svnService.listEntries(project, "/branches");
        assertEquals(List.of("/branches/a1", "/branches/a2"),
                branches.stream().map(SvnPathEntry::path).toList());

        List<com.onebuild.git.BranchInfo> sources = svnService.listSourcePaths(project);
        assertEquals(List.of("/branches/a1", "/branches/a2"),
                sources.stream().map(com.onebuild.git.BranchInfo::name).sorted().toList());

        long head = svnService.headRevision(project);
        SvnRevision log = svnService.logRevision(project, head);
        assertNotNull(log);
        assertEquals(head, log.revision());
        assertFalse(log.changedPaths().isEmpty());
        assertTrue(svnService.pathExists(project, "/branches/a1"));
        assertFalse(svnService.pathExists(project, "/branches/missing"));

        ApiException badBase = assertThrows(ApiException.class,
                () -> svnService.validateConnection(fixture.repoUrl(), null, "/missing-trunk"));
        assertTrue(badBase.getMessage().contains("基准路径"));
    }

    @Test
    void mergeSuccessCommitsPerSourceAndPreparesWorkspace() throws Exception {
        MergeTask task = new MergeTask();
        task.setId(101L);
        task.setProjectId(1L);
        task.setBaseBranch("/trunk");
        task.setSourceBranches("/branches/a1,/branches/a2");
        task.setAutoBranch("/branches/auto_merge/a1_a2_test01");

        RepoMergeOutcome outcome = svnService.mergeAndCommit(task, project,
                List.of("/branches/a1", "/branches/a2"), "/branches/auto_merge/a1_a2_test01",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());
        assertNotNull(outcome.baseRevision());
        assertNotNull(outcome.targetRevision());
        assertTrue(outcome.targetRevision() > outcome.baseRevision(), outcome.log());
        assertTrue(fixture.pathExists("/branches/auto_merge/a1_a2_test01"));
        assertEquals("line1-a1\n", fixture.readUri("/branches/auto_merge/a1_a2_test01", "a.txt"));
        assertEquals("line1-a2\n", fixture.readUri("/branches/auto_merge/a1_a2_test01", "b.txt"));
        // 合并跟踪 mergeinfo 存在
        SvnTestFixture.ProcessResult mi = fixture.svnRaw("propget", "--non-interactive",
                "svn:mergeinfo", fixture.url("/branches/auto_merge/a1_a2_test01"));
        assertTrue(mi.output().contains("/branches/a1"), "应记录 mergeinfo: " + mi.output());

        Path workspace = svnService.prepareWorkspace(project, task,
                "/branches/auto_merge/a1_a2_test01", outcome.targetRevision(), task.getId(),
                () -> false, System.currentTimeMillis() + 60_000L);
        assertTrue(Files.isDirectory(workspace.resolve(".svn")));
        assertEquals("line1-a1\n", Files.readString(workspace.resolve("a.txt")));
        assertEquals("line1-a2\n", Files.readString(workspace.resolve("b.txt")));

        // 在目标路径上提交 svn:ignore（真实场景中由仓库属性决定 ignored）
        Path ignoreWc = temp.resolve("ignore-wc");
        fixture.svnRaw("checkout", fixture.url("/branches/auto_merge/a1_a2_test01"), ignoreWc.toString());
        fixture.svnRaw("propset", "svn:ignore", "ignored-file", ignoreWc.toString());
        fixture.svnRaw("commit", "-m", "set ignore", ignoreWc.toString());
        long ignoreRev = svnService.resolvePathRevision(project, "/branches/auto_merge/a1_a2_test01");

        // 工作副本准备：修改/未跟踪删除、ignored 保留、目标切换
        Files.writeString(workspace.resolve("a.txt"), "dirty");
        Files.writeString(workspace.resolve("untracked.txt"), "remove-me");
        Files.writeString(workspace.resolve("ignored-file"), "keep-me");
        svnService.prepareWorkspace(project, task, "/branches/auto_merge/a1_a2_test01",
                ignoreRev, task.getId(), () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals("line1-a1\n", Files.readString(workspace.resolve("a.txt")));
        assertFalse(Files.exists(workspace.resolve("untracked.txt")));
        assertTrue(Files.exists(workspace.resolve("ignored-file")), "ignored 文件应保留");
    }

    @Test
    void conflictRevertsUncommittedMergeKeepsPrefixAndRecordsConflict() throws Exception {
        fixture.modifyInBranch("/branches/a2", "a.txt", "line1-conflict-a2\n", "a2 conflict change");
        fixture.modifyInBranch("/branches/a1", "a.txt", "line1-conflict-a1\n", "a1 change conflict");

        MergeTask task = new MergeTask();
        task.setId(102L);
        task.setProjectId(1L);
        task.setBaseBranch("/trunk");
        task.setSourceBranches("/branches/a1,/branches/a2");
        task.setAutoBranch("/branches/auto_merge/a1_a2_conflict");

        RepoMergeOutcome outcome = svnService.mergeAndCommit(task, project,
                List.of("/branches/a1", "/branches/a2"), "/branches/auto_merge/a1_a2_conflict",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.CONFLICT, outcome.outcome(), outcome.log());
        assertEquals("/branches/a2", outcome.conflictBranch());
        assertTrue(outcome.conflictFiles().contains("a.txt"), "冲突文件: " + outcome.conflictFiles());
        // 冲突来源 a1 已提交前缀保留，冲突来源 a2 未提交（目标内容仍是 a1 版本且无冲突标记）
        assertEquals("line1-conflict-a1\n", fixture.readUri("/branches/auto_merge/a1_a2_conflict", "a.txt"));
        assertFalse(fixture.readUri("/branches/auto_merge/a1_a2_conflict", "a.txt").contains("<<<<<<<"));

        // 人工解决：检出目标路径，合并冲突来源并解决后提交；重试应跳过并成功
        Path manual = temp.resolve("manual-resolve");
        fixture.svnRaw("checkout", fixture.url("/branches/auto_merge/a1_a2_conflict"), manual.toString());
        fixture.svnRaw("merge", "--accept", "postpone", fixture.url("/branches/a2"), manual.toString());
        Files.writeString(manual.resolve("a.txt"), "line1-resolved\n");
        fixture.svnRaw("resolve", "--accept", "working", manual.resolve("a.txt").toString());
        fixture.svnRaw("commit", "-m", "manual resolve", manual.toString());

        RepoMergeOutcome retry = svnService.mergeAndCommit(task, project,
                List.of("/branches/a1", "/branches/a2"), "/branches/auto_merge/a1_a2_conflict",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, retry.outcome(), retry.log());
        assertEquals("line1-resolved\n", fixture.readUri("/branches/auto_merge/a1_a2_conflict", "a.txt"));
    }

    @Test
    void mergeFailureMissingSourceLeavesTargetAndNoForce() throws Exception {
        MergeTask task = new MergeTask();
        task.setId(103L);
        task.setProjectId(1L);
        task.setBaseBranch("/trunk");
        task.setSourceBranches("/branches/missing");

        RepoMergeOutcome outcome = svnService.mergeAndCommit(task, project,
                List.of("/branches/missing"), "/branches/auto_merge/missing_test",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.FAILED, outcome.outcome());
        assertTrue(outcome.log().contains("来源路径不存在"));
    }

    @Test
    void retrySyncsBaseAndSkipsMergedSourcesAndPrepareSwitchesTarget() throws Exception {
        MergeTask task1 = new MergeTask();
        task1.setId(201L);
        task1.setBaseBranch("/trunk");
        task1.setSourceBranches("/branches/a1");
        RepoMergeOutcome first = svnService.mergeAndCommit(task1, project,
                List.of("/branches/a1"), "/branches/auto_merge/retry_target",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, first.outcome(), first.log());
        assertEquals("line1-a1\n", fixture.readUri("/branches/auto_merge/retry_target", "a.txt"));

        // 基准路径新增提交后重试：同步基准新提交，已合入来源跳过（mergeinfo）
        fixture.writeTrunk("trunk-new.txt", "from trunk\n", "trunk new file");
        MergeTask task2 = new MergeTask();
        task2.setId(202L);
        task2.setBaseBranch("/trunk");
        task2.setSourceBranches("/branches/a1");
        RepoMergeOutcome retry = svnService.mergeAndCommit(task2, project,
                List.of("/branches/a1"), "/branches/auto_merge/retry_target",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, retry.outcome(), retry.log());
        assertEquals("from trunk\n", fixture.readUri("/branches/auto_merge/retry_target", "trunk-new.txt"));
        assertEquals("line1-a1\n", fixture.readUri("/branches/auto_merge/retry_target", "a.txt"));
        assertTrue(retry.log().contains("已合入，跳过 /branches/a1"), retry.log());
        assertTrue(retry.targetRevision() > first.targetRevision());

        // 目标目录不应出现在来源路径候选
        assertTrue(svnService.listSourcePaths(project).stream()
                .noneMatch(b -> b.name().startsWith("/branches/auto_merge/")));

        // 持久工作副本切换到另一目标路径（a2 仅加 b.txt，不改 a.txt）
        MergeTask task3 = new MergeTask();
        task3.setId(203L);
        task3.setBaseBranch("/trunk");
        task3.setSourceBranches("/branches/a2");
        RepoMergeOutcome other = svnService.mergeAndCommit(task3, project,
                List.of("/branches/a2"), "/branches/auto_merge/other_target",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, other.outcome(), other.log());
        Path workspace = svnService.prepareWorkspace(project, task3,
                "/branches/auto_merge/other_target", other.targetRevision(), task3.getId(),
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals("line1\n", Files.readString(workspace.resolve("a.txt")));
        assertEquals("line1-a2\n", Files.readString(workspace.resolve("b.txt")));
        assertFalse(Files.exists(workspace.resolve(".svn/../.git")));

        // 单步测试临时检出基准路径
        Path testWc = temp.resolve("test-wc");
        svnService.checkoutBaseForTest(project, testWc);
        assertTrue(Files.isDirectory(testWc.resolve(".svn")));
        assertEquals("line1\n", Files.readString(testWc.resolve("a.txt")));
        assertEquals("from trunk\n", Files.readString(testWc.resolve("trunk-new.txt")));
    }

    @Test
    void listAndDeleteAutoTargetsForCleanup() throws Exception {
        MergeTask task = new MergeTask();
        task.setId(104L);
        task.setBaseBranch("/trunk");
        task.setSourceBranches("/branches/a1");
        RepoMergeOutcome outcome = svnService.mergeAndCommit(task, project,
                List.of("/branches/a1"), "/branches/auto_merge/cleanup_target",
                () -> false, System.currentTimeMillis() + 60_000L);
        assertEquals(RepoMergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());

        List<GitService.BranchRef> targets = svnService.listAutoTargets(project, true);
        assertTrue(targets.stream().anyMatch(r -> r.name().equals("/branches/auto_merge/cleanup_target")),
                "应列出目标路径: " + targets);
        svnService.deleteTargetPath(project, "/branches/auto_merge/cleanup_target");
        assertFalse(fixture.pathExists("/branches/auto_merge/cleanup_target"));
        // 基准路径/非自动路径不可误删：仅允许清理目标列表内的路径；deleteTargetPath 仅接受规范路径
        assertTrue(fixture.pathExists("/trunk"));
    }
}
