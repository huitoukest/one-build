package com.onebuild.task;

import com.onebuild.audit.AuditLogRepository;
import com.onebuild.config.AppProperties;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 强制取消：接口语义、锁释放、审计、并发保护与权限。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-force-cancel/logs/one-build.log",
        "one-build.workspace.root=target/test-home-force-cancel/workspace-root",
        "test.context=force-cancel"})
@AutoConfigureMockMvc
class TaskForceCancelIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-force-cancel").toAbsolutePath().normalize();
            if (Files.exists(home)) {
                try (Stream<Path> walk = Files.walk(home)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            p.toFile().setWritable(true);
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
            Files.createDirectories(home);
            System.setProperty("one-build.home", home.toString());
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TempDir
    Path temp;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AppProperties props;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private ProjectLockRepository lockRepository;
    @Autowired
    private AuditLogRepository auditLogRepository;
    @Autowired
    private TaskStateGuard stateGuard;

    private GitCommandRunner runner;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        runner = new GitCommandRunner(props);
        repo = temp.resolve("src-" + System.nanoTime());
        Files.createDirectories(repo);
        git("init", "-b", "master", ".");
        git("config", "user.email", "it@local");
        git("config", "user.name", "it");
        Files.writeString(repo.resolve("base.txt"), "base\n");
        git("add", ".");
        git("commit", "-m", "base");
    }

    private Project project(String name) {
        return project(name, repo.toString());
    }

    private Project project(String name, String repoUrl) {
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl(repoUrl);
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void forceCancelReleasesLockWritesAuditAndRejectsTerminal() throws Exception {
        Project project = project("force-" + System.nanoTime());
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setStatus("PENDING");
        task.setBaseBranch("master");
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedByName("admin");
        taskRepository.saveAndFlush(task);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(project.getId());
        lock.setTaskId(task.getId());
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);

        mockMvc.perform(post("/api/tasks/" + task.getId() + "/force-cancel")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"发布窗口已关闭\"}"))
                .andExpect(status().isOk());
        MergeTask saved = taskRepository.findById(task.getId()).orElseThrow();
        assertEquals("CANCELLED", saved.getStatus());
        assertEquals(Boolean.TRUE, saved.getForceCancelled());
        assertTrue(saved.getMessage().contains("发布窗口已关闭"));
        assertNotNull(saved.getFinishedAt());
        assertTrue(lockRepository.findById(project.getId()).isEmpty(), "强制取消应立即释放项目锁");
        assertTrue(auditLogRepository.findAll().stream().anyMatch(a ->
                "FORCE_CANCEL".equals(a.getAction())
                        && String.valueOf(task.getId()).equals(a.getTargetId())
                        && String.valueOf(a.getDetail()).contains("发布窗口已关闭")));

        // 已终态 400；原因缺失 400
        mockMvc.perform(post("/api/tasks/" + task.getId() + "/force-cancel")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"再次取消\"}"))
                .andExpect(status().isBadRequest());

        Project project2 = project("force2-" + System.nanoTime(), repo.toString() + "-unused");
        MergeTask pending = new MergeTask();
        pending.setTaskType("TRIGGER");
        pending.setProjectId(project2.getId());
        pending.setStatus("PENDING");
        pending.setCreatedAt(LocalDateTime.now());
        taskRepository.saveAndFlush(pending);
        mockMvc.perform(post("/api/tasks/" + pending.getId() + "/force-cancel")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void staleOrchestratorSaveCannotOverwriteForceCancelledTerminal() {
        Project project = project("force-guard-" + System.nanoTime());
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setStatus("PENDING");
        task.setCreatedAt(LocalDateTime.now());
        task = taskRepository.saveAndFlush(task);
        MergeTask stale = taskRepository.findById(task.getId()).orElseThrow();

        stateGuard.forceCancel(task.getId(), "强制取消: 并发测试", LocalDateTime.now());
        stale.setStatus("SUCCESS");
        stale.setMessage("全部步骤成功");
        stale.setStepCurrent(9);
        boolean saved = stateGuard.saveUnlessForced(stale);
        assertFalse(saved, "强制取消后编排器旧对象保存必须被抑制");
        MergeTask db = taskRepository.findById(task.getId()).orElseThrow();
        assertEquals("CANCELLED", db.getStatus());
        assertEquals(Boolean.TRUE, db.getForceCancelled());
        assertEquals("强制取消: 并发测试", db.getMessage());
        assertEquals("CANCELLED", stale.getStatus());
        assertEquals(Boolean.TRUE, stale.getForceCancelled());
    }

    @Test
    @WithMockUser(username = "alice", roles = "USER")
    void normalUserCannotForceCancel() throws Exception {
        Project project = project("force-user-" + System.nanoTime());
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setStatus("PENDING");
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedByName("alice");
        taskRepository.saveAndFlush(task);
        mockMvc.perform(post("/api/tasks/" + task.getId() + "/force-cancel")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
    }

    @AfterEach
    void cleanLocks() {
        lockRepository.deleteAll();
    }

    private void git(String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        GitResult r = runner.run(repo, "it:" + repo, cmd);
        if (!r.ok()) {
            throw new IllegalStateException("git failed: " + r.output());
        }
    }
}
