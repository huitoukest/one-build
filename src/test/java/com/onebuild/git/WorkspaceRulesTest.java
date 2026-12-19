package com.onebuild.git;

import cn.hutool.json.JSONUtil;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 工作空间规则系列（FILE_PATH 直连/非 bare 校验/ignored 保留/purge 防删源，远程命名/布局/目录树/改名移动）。
 * 对应 design §11.4 的 FilePathWorkspaceTest / RemoteWorkspaceLayoutTest /
 * ProjectLifecycleWorkspaceTest / WorkspaceRenameLifecycleTest（合并于本类）。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-ws-rules/logs/one-build.log",
        "one-build.workspace.root=target/test-home-ws-rules/workspace-root",
        "test.context=ws-rules"})
@AutoConfigureMockMvc
class WorkspaceRulesTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-ws-rules").toAbsolutePath().normalize();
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
    private EnvironmentRepository environmentRepository;
    @Autowired
    private TriggerConfigRepository configRepository;
    @Autowired
    private TriggerStepRepository stepRepository;

    private GitCommandRunner runner;

    @BeforeEach
    void setUp() {
        runner = new GitCommandRunner(props);
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void filePathPrepareUsesSourcePathAndNoBareCache() throws Exception {
        Path source = initWorkRepo("ws-file-src-" + System.nanoTime());
        Project project = project("ws-file-" + System.nanoTime(), "FILE_PATH", source.toString());
        TriggerConfig config = config(project);
        userStep(config);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");

        MvcResult tree = mockMvc.perform(get("/api/projects/" + project.getId() + "/workspace-tree"))
                .andExpect(status().isOk()).andReturn();
        String treeBody = tree.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(true, JsonPath.read(treeBody, "$.data.available"));
        assertEquals(source.toAbsolutePath().normalize().toString(), JsonPath.read(treeBody, "$.data.root"));
        assertFalse(Files.exists(bare(project.getId())), "FILE_PATH 不应创建 bare 缓存");

        // 修改源路径：ignored 保留、未跟踪删除、跟踪文件还原（.gitignore 已在 master/a1 提交）
        Files.writeString(source.resolve("keep.ignored"), "should-stay\n");
        Files.writeString(source.resolve("untracked.tmp"), "temp\n");
        Files.writeString(source.resolve("src.txt"), "locally-modified\n");
        long again = trigger(project, config);
        awaitTerminal(again, "SUCCESS");
        assertTrue(Files.exists(source.resolve("keep.ignored")));
        assertFalse(Files.exists(source.resolve("untracked.tmp")));
        assertEquals("from-a1", Files.readString(source.resolve("src.txt")).trim());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void filePathPurgeNeverDeletesSourcePath() throws Exception {
        Path source = initWorkRepo("ws-purge-src-" + System.nanoTime());
        Files.writeString(source.resolve("sentinel.txt"), "must-survive\n");
        Project project = project("ws-purge-" + System.nanoTime(), "FILE_PATH", source.toString());
        mockMvc.perform(delete("/api/projects/" + project.getId()).with(csrf()))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/projects/" + project.getId() + "/purge").with(csrf()))
                .andExpect(status().isOk());
        assertTrue(Files.exists(source.resolve("sentinel.txt")), "purge 绝不能删除 FILE_PATH 源路径");
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void remoteWorkspaceLayoutAndTree() throws Exception {
        Path bareRemote = initBareRemote("ws-remote-" + System.nanoTime());
        Project project = project("Hello World! ws-" + System.nanoTime(), "GIT_HTTP",
                bareRemote.toString().replace("\\", "/"));
        TriggerConfig config = config(project);
        userStep(config);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");

        Path expected = workspaceRoot()
                .resolve(project.getId() + "_" + GitService.sanitizeWorkspaceName(project.getName()));
        assertTrue(Files.exists(expected.resolve(".git")), "远程工作空间应位于 <root>/<id>_<cleanName20>");
        MvcResult tree = mockMvc.perform(get("/api/projects/" + project.getId() + "/workspace-tree"))
                .andExpect(status().isOk()).andReturn();
        String body = tree.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected.toString(), JsonPath.read(body, "$.data.root"));
        assertEquals(true, JsonPath.read(body, "$.data.available"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void renameMovesRemoteWorkspaceBestEffort() throws Exception {
        Path bareRemote = initBareRemote("ws-rename-" + System.nanoTime());
        Project project = project("Old Name ws-" + System.nanoTime(), "GIT_HTTP",
                bareRemote.toString().replace("\\", "/"));
        TriggerConfig config = config(project);
        userStep(config);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");

        Path root = workspaceRoot();
        Path oldDir = root.resolve(project.getId() + "_" + GitService.sanitizeWorkspaceName(project.getName()));
        assertTrue(Files.isDirectory(oldDir));
        String newName = "New Name ws-" + System.nanoTime();
        MvcResult updated = mockMvc.perform(put("/api/projects/" + project.getId()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + newName + "\",\"repoUrl\":\""
                                + bareRemote.toString().replace("\\", "/")
                                + "\",\"repoType\":\"GIT_HTTP\",\"baseBranch\":\"master\"}"))
                .andExpect(status().isOk()).andReturn();
        assertEquals(newName, JsonPath.read(updated.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.name"));
        Path newDir = root.resolve(project.getId() + "_" + GitService.sanitizeWorkspaceName(newName));
        assertTrue(Files.isDirectory(newDir.resolve(".git")), "改名后工作空间应移动到新目录");
        assertFalse(Files.exists(oldDir), "旧目录应被 best-effort 移动");
    }

    // -------- helpers

    private Path initWorkRepo(String name) throws Exception {
        Path source = temp.resolve(name);
        Files.createDirectories(source);
        git(source, "init", "-b", "master", ".");
        git(source, "config", "user.email", "it@local");
        git(source, "config", "user.name", "it");
        Files.writeString(source.resolve("src.txt"), "base\n");
        Files.writeString(source.resolve(".gitignore"), "keep.ignored\n");
        git(source, "add", ".");
        git(source, "commit", "-m", "base");
        git(source, "checkout", "-b", "a1");
        Files.writeString(source.resolve("src.txt"), "from-a1\n");
        git(source, "commit", "-am", "a1");
        git(source, "checkout", "master");
        return source;
    }

    private Path initBareRemote(String name) throws Exception {
        Path work = initWorkRepo(name + "-work");
        Path bare = temp.resolve(name + ".git");
        git(work, "clone", "--bare", work.toString(), bare.toString());
        return bare;
    }

    private Project project(String name, String type, String url) {
        Project p = new Project();
        p.setName(name);
        p.setRepoUrl(url);
        p.setRepoType(type);
        p.setBaseBranch("master");
        p.setAutoPush(true);
        p.setEnabled(true);
        p.setDeleteBatchId(0L);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(p);
    }

    private TriggerConfig config(Project project) {
        Environment env = new Environment();
        String suffix = String.valueOf(System.nanoTime());
        env.setName("ws-env-" + suffix);
        env.setEnvKey("ws-env-" + suffix);
        env.setEnvJson("{}");
        env.setEnabled(true);
        env.setDeleteBatchId(0L);
        env.setCreatedAt(LocalDateTime.now());
        env.setUpdatedAt(LocalDateTime.now());
        env = environmentRepository.saveAndFlush(env);
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(env.getId());
        config.setEnabled(true);
        config.setOverallTimeoutSeconds(180);
        config.setDeleteBatchId(0L);
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        return configRepository.saveAndFlush(config);
    }

    private void userStep(TriggerConfig config) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(900);
        step.setStepCategory(3);
        step.setSortValue(100);
        step.setName("echo-step");
        step.setStepType("SCRIPT");
        step.setConfigJson(JSONUtil.createObj().set("command", "echo WS_OK").set("shell", "auto").toString());
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(60);
        step.setPollIntervalSeconds(0);
        step.setEnabled(true);
        step.setDeleteBatchId(0L);
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        stepRepository.saveAndFlush(step);
    }

    private long trigger(Project project, TriggerConfig config) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + config.getEnvironmentId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk()).andReturn();
        return ((Number) JsonPath.read(created.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id")).longValue();
    }

    private void awaitTerminal(long taskId, String expected) throws Exception {
        for (int i = 0; i < 300; i++) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId)).andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                    "$.data.task.status");
            if (expected.equals(status)) {
                return;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("unexpected terminal " + status);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timeout task " + taskId);
    }

    /** 与 GitService.workspaceRoot 一致：相对根相对 one-build.home 解析。 */
    private Path workspaceRoot() {
        String raw = props.getWorkspace().getRoot();
        if (raw == null || raw.trim().isEmpty()) {
            raw = com.onebuild.config.AppProperties.Workspace.DEFAULT_ROOT;
        }
        Path root = Paths.get(raw.trim());
        return (root.isAbsolute() || raw.trim().startsWith("/") || raw.trim().startsWith("\\"))
                ? root.toAbsolutePath().normalize()
                : Paths.get(props.getHome()).toAbsolutePath().normalize()
                        .resolve(root).toAbsolutePath().normalize();
    }

    private Path bare(Long projectId) {
        return Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve(props.getGit().getRepoCacheDir()).resolve(projectId + ".git");
    }

    private void git(Path dir, String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        GitResult r = runner.run(dir, "git:" + dir, cmd);
        if (!r.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + r.output());
        }
    }
}
