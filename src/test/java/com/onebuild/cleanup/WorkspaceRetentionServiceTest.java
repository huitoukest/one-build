package com.onebuild.cleanup;

import com.onebuild.audit.AuditService;
import com.onebuild.config.AppProperties;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskEnums;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceRetentionServiceTest {

    @TempDir
    Path temp;

    private AppProperties props;
    private GitService gitService;
    private ProjectRepository projectRepository;
    private MergeTaskRepository taskRepository;
    private ProjectLockRepository lockRepository;
    private AuditService auditService;
    private WorkspaceRetentionService service;
    private Path root;
    private LocalDateTime now;

    @BeforeEach
    void setUp() throws IOException {
        Path home = Files.createDirectories(temp.resolve("home"));
        root = Files.createDirectories(temp.resolve("workspace-root"));
        props = new AppProperties();
        props.setHome(home.toString());
        props.getWorkspace().setRoot(root.toString());
        gitService = new GitService(props, new GitCommandRunner(props));
        projectRepository = mock(ProjectRepository.class);
        taskRepository = mock(MergeTaskRepository.class);
        lockRepository = mock(ProjectLockRepository.class);
        auditService = mock(AuditService.class);
        service = new WorkspaceRetentionService(projectRepository, taskRepository, lockRepository,
                gitService, props, auditService);
        now = LocalDateTime.now();
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of());
        when(lockRepository.existsById(any())).thenReturn(false);
        when(taskRepository.existsByProjectIdAndStatusIn(any(), anyCollection())).thenReturn(false);
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(any())).thenReturn(Optional.empty());
    }

    private Project project(long id, String repoType, String repoUrl) {
        Project p = new Project();
        p.setId(id);
        p.setName("proj-" + id);
        p.setRepoType(repoType);
        p.setRepoUrl(repoUrl);
        return p;
    }

    private Path workspaceWithFile(Project p) throws IOException {
        Path ws = gitService.workspacePath(p);
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("data.txt"), "content");
        return ws;
    }

    private MergeTask task(long id, String status, LocalDateTime finishedAt, LocalDateTime createdAt) {
        MergeTask t = new MergeTask();
        t.setId(id);
        t.setStatus(status);
        t.setFinishedAt(finishedAt);
        t.setCreatedAt(createdAt);
        return t;
    }

    private void prepare(Project p, MergeTask last) {
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(p));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(p.getId())).thenReturn(Optional.ofNullable(last));
    }

    @Test
    void disabledWhenDaysZeroOrNegative() {
        for (int days : new int[]{0, -1}) {
            props.getWorkspace().setKeepOnFailureDays(days);
            assertEquals(0, service.cleanExpired());
        }
        verify(projectRepository, never()).findByDeletedAtIsNullOrderByIdDesc();
        verify(auditService, never()).recordAs(any(), any(), any(), any(), any());
    }

    @Test
    void defaultThreeDaysIgnoresRecentFailureAndWritesAudit() throws IOException {
        Project old = project(101L, "GIT_HTTP", "https://example.com/repo1.git");
        Path oldWs = workspaceWithFile(old);
        prepare(old, task(9001L, "FAILED", now.minusDays(4), now.minusDays(5)));

        assertEquals(1, service.cleanExpired());
        assertFalse(Files.exists(oldWs));
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditService).recordAs(eq("system"), eq("CLEANUP"), eq("WORKSPACE"),
                eq("101"), detail.capture());
        assertTrue(detail.getValue().contains("days=3"));
        assertTrue(detail.getValue().contains("taskId=9001"));
        assertTrue(detail.getValue().contains("status=FAILED"));
        assertTrue(detail.getValue().contains("workspace=" + oldWs.getFileName()));
        assertFalse(detail.getValue().contains(root.toString()), "审计不得输出完整本机绝对路径");

        Project recent = project(102L, "GIT_HTTP", "https://example.com/repo2.git");
        Path recentWs = workspaceWithFile(recent);
        prepare(recent, task(9002L, "FAILED", now.minusDays(2), now.minusDays(3)));
        assertEquals(0, service.cleanExpired());
        assertTrue(Files.exists(recentWs));
    }

    @Test
    void cleansOnlyFailureStatuses() throws IOException {
        for (String status : List.of("FAILED", "TIMEOUT", "CONFLICT")) {
            Project p = project(status.hashCode() & 0xffffL, "GIT_SSH", "git@example.com:repo.git");
            Path ws = workspaceWithFile(p);
            prepare(p, task(1L, status, now.minusDays(5), now.minusDays(6)));
            assertEquals(1, service.cleanExpired(), status);
            assertFalse(Files.exists(ws), status);
        }
        for (String status : List.of("CANCELLED", "INTERRUPTED", "SUCCESS", "MERGED")) {
            Project p = project(status.hashCode() & 0xffffL, "GIT_HTTP", "https://example.com/repo.git");
            Path ws = workspaceWithFile(p);
            prepare(p, task(2L, status, now.minusDays(10), now.minusDays(11)));
            assertEquals(0, service.cleanExpired(), status);
            assertTrue(Files.exists(ws), status);
        }
    }

    @Test
    void keepsWhenLastTaskSucceededEvenIfOldFailureExists() throws IOException {
        Project p = project(201L, "GIT_HTTP", "https://example.com/repo.git");
        Path ws = workspaceWithFile(p);
        prepare(p, task(3002L, "SUCCESS", now.minusDays(1), now.minusDays(2)));
        assertEquals(0, service.cleanExpired());
        assertTrue(Files.exists(ws));
    }

    @Test
    void skipsLockedOrActiveProjects() throws IOException {
        Project locked = project(301L, "GIT_HTTP", "https://example.com/locked.git");
        Path lockedWs = workspaceWithFile(locked);
        Project active = project(302L, "GIT_HTTP", "https://example.com/active.git");
        Path activeWs = workspaceWithFile(active);
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(locked, active));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(any()))
                .thenReturn(Optional.of(task(1L, "FAILED", now.minusDays(9), now.minusDays(10))));
        when(lockRepository.existsById(301L)).thenReturn(true);
        when(taskRepository.existsByProjectIdAndStatusIn(302L, TaskEnums.ACTIVE_STATUSES)).thenReturn(true);

        assertEquals(0, service.cleanExpired());
        assertTrue(Files.exists(lockedWs));
        assertTrue(Files.exists(activeWs));
        verify(auditService, never()).recordAs(any(), any(), any(), any(), any());
    }

    @Test
    void missingDirectoryIsIdempotentWithoutAudit() {
        Project p = project(401L, "GIT_HTTP", "https://example.com/missing.git");
        prepare(p, task(1L, "TIMEOUT", now.minusDays(8), now.minusDays(9)));
        assertEquals(0, service.cleanExpired());
        verify(auditService, never()).recordAs(any(), any(), any(), any(), any());
    }

    @Test
    void neverDeletesFilePathSourceDirectory() throws IOException {
        Path source = Files.createDirectories(temp.resolve("local-source"));
        Files.writeString(source.resolve("keep.txt"), "source");
        Project p = project(501L, "FILE_PATH", source.toString());
        prepare(p, task(1L, "FAILED", now.minusDays(20), now.minusDays(21)));
        assertEquals(0, service.cleanExpired());
        assertTrue(Files.exists(source.resolve("keep.txt")));
        verify(auditService, never()).recordAs(any(), any(), any(), any(), any());
    }

    @Test
    void cleansSvnRemoteWorkspace() throws IOException {
        Project p = project(601L, "SVN", "svn://example.com/repo");
        Path ws = workspaceWithFile(p);
        prepare(p, task(1L, "CONFLICT", now.minusDays(4), now.minusDays(5)));
        assertEquals(1, service.cleanExpired());
        assertFalse(Files.exists(ws));
    }

    @Test
    void skipsOutsideRootAndNonDirectoryPaths() throws IOException {
        GitService mockGit = mock(GitService.class);
        Project escaped = project(702L, "GIT_HTTP", "https://example.com/escape.git");
        Path escapedDir = Files.createDirectories(temp.resolve("escaped-dir"));
        Files.writeString(escapedDir.resolve("keep.txt"), "safe");
        when(mockGit.isRemote(escaped)).thenReturn(true);
        when(mockGit.workspaceRoot()).thenReturn(root);
        when(mockGit.workspacePath(escaped)).thenReturn(escapedDir);
        when(mockGit.repoPath(escaped)).thenReturn(temp.resolve("bare.git"));
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(escaped));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(702L))
                .thenReturn(Optional.of(task(2L, "FAILED", now.minusDays(8), now.minusDays(9))));
        WorkspaceRetentionService guarded = new WorkspaceRetentionService(projectRepository, taskRepository,
                lockRepository, mockGit, props, auditService);
        assertEquals(0, guarded.cleanExpired());
        assertTrue(Files.exists(escapedDir.resolve("keep.txt")));

        // 工作空间路径位于 root 下但为普通文件（非目录）时跳过且不删除
        Project fileProj = project(701L, "GIT_HTTP", "https://example.com/file.git");
        Path fileWs = root.resolve("701_proj701");
        Files.writeString(fileWs, "not-a-dir");
        when(mockGit.isRemote(fileProj)).thenReturn(true);
        when(mockGit.workspacePath(fileProj)).thenReturn(fileWs);
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(fileProj));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(701L))
                .thenReturn(Optional.of(task(1L, "FAILED", now.minusDays(8), now.minusDays(9))));
        assertEquals(0, guarded.cleanExpired());
        assertTrue(Files.exists(fileWs));
        verify(auditService, never()).recordAs(any(), any(), any(), any(), any());
    }

    @Test
    void perProjectFailureDoesNotBlockOthers() throws IOException {
        Project broken = project(801L, "GIT_HTTP", "https://example.com/broken.git");
        Project good = project(802L, "GIT_HTTP", "https://example.com/good.git");
        Path goodWs = workspaceWithFile(good);
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(broken, good));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(801L)).thenThrow(new IllegalStateException("db error"));
        when(taskRepository.findFirstByProjectIdOrderByIdDesc(802L))
                .thenReturn(Optional.of(task(3L, "TIMEOUT", now.minusDays(6), now.minusDays(7))));
        assertEquals(1, service.cleanExpired());
        assertFalse(Files.exists(goodWs));
    }
}
