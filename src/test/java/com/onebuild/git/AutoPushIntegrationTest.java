package com.onebuild.git;

import cn.hutool.json.JSONUtil;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskStep;
import com.onebuild.task.TaskStepRepository;
import com.onebuild.trigger.BuiltinStepKeys;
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
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** autoPush↔AUTO3 映射：API 缺省/切换/busy、关闭仅本地缓存、开启普通 push 清缓存、FILE_PATH 不适用。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-autopush/logs/one-build.log",
        "one-build.workspace.root=target/test-home-autopush/workspace-root",
        "test.context=autopush"})
@AutoConfigureMockMvc
class AutoPushIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-autopush").toAbsolutePath().normalize();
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
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private TaskStepRepository taskStepRepository;
    @Autowired
    private ProjectLockRepository lockRepository;

    private GitCommandRunner runner;
    private Path remoteBare;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        runner = new GitCommandRunner(props);
        remoteBare = temp.resolve("remote.git");
        work = temp.resolve("work");
        Files.createDirectories(work);
        git(work, "init", "-b", "master", ".");
        git(work, "config", "user.email", "it@local");
        git(work, "config", "user.name", "it");
        Files.writeString(work.resolve("build.txt"), "base\n");
        git(work, "add", ".");
        git(work, "commit", "-m", "base");
        git(work, "clone", "--bare", work.toString(), remoteBare.toString());
        git(work, "checkout", "-b", "a1");
        Files.writeString(work.resolve("build.txt"), "from-a1\n");
        git(work, "commit", "-am", "a1");
        git(work, "push", remoteBare.toString(), "a1");
        git(work, "checkout", "master");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void apiAutoPushDefaultsSwitchAndBusy() throws Exception {
        String body = "{\"name\":\"%s\",\"repoUrl\":\"%s\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"%s}";
        MvcResult created = mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "ap-default-" + System.nanoTime(),
                                work.toString().replace("\\", "/"), "")))
                .andExpect(status().isOk()).andReturn();
        assertEquals(true, JsonPath.read(created.getResponse().getContentAsString(), "$.data.autoPush"));

        MvcResult off = mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "ap-off-" + System.nanoTime(),
                                remoteBare.toString().replace("\\", "/"), ",\"autoPush\":false")))
                .andExpect(status().isOk()).andReturn();
        long id = ((Number) JsonPath.read(off.getResponse().getContentAsString(), "$.data.id")).longValue();
        assertEquals(false, JsonPath.read(off.getResponse().getContentAsString(), "$.data.autoPush"));
        // update 不带 autoPush 保持
        MvcResult kept = mockMvc.perform(put("/api/projects/" + id).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "ap-off-" + id,
                                remoteBare.toString().replace("\\", "/"), "")))
                .andExpect(status().isOk()).andReturn();
        assertEquals(false, JsonPath.read(kept.getResponse().getContentAsString(), "$.data.autoPush"));
        // 显式开启
        MvcResult on = mockMvc.perform(put("/api/projects/" + id).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "ap-off-" + id,
                                remoteBare.toString().replace("\\", "/"), ",\"autoPush\":true")))
                .andExpect(status().isOk()).andReturn();
        assertEquals(true, JsonPath.read(on.getResponse().getContentAsString(), "$.data.autoPush"));

        // busy 时修改开关 409
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(id);
        lock.setTaskId(999L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        mockMvc.perform(put("/api/projects/" + id).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "ap-off-" + id,
                                remoteBare.toString().replace("\\", "/"), ",\"autoPush\":false")))
                .andExpect(status().isConflict());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void autoPushDisabledKeepsTargetInLocalBareCacheOnly() throws Exception {
        Project project = remoteProject("ap-off-run-" + System.nanoTime(), false);
        TriggerConfig config = config(project);
        newUserStep(config);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");
        String target = taskRepository.findById(taskId).orElseThrow().getAutoBranch();
        assertFalse(refExists(remoteBare, "refs/heads/" + target), "autoPush=false 不应推远端目标");
        assertTrue(refExists(bare(project.getId()), "refs/one-build/targets/" + target),
                "合并结果应仅存本地 bare 缓存");
        assertEquals(3, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
        assertTrue(taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).stream()
                .noneMatch(s -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(s.getBuiltinKey())));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void autoPushEnabledPushesRemoteAndClearsLocalCache() throws Exception {
        Project project = remoteProject("ap-on-run-" + System.nanoTime(), false);
        TriggerConfig config = config(project);
        newUserStep(config);
        long first = trigger(project, config);
        awaitTerminal(first, "SUCCESS");
        String target = taskRepository.findById(first).orElseThrow().getAutoBranch();

        project.setAutoPush(true);
        projectRepository.saveAndFlush(project);
        long second = trigger(project, config);
        awaitTerminal(second, "SUCCESS");
        assertTrue(refExists(remoteBare, "refs/heads/" + target), "开启后应普通 push 创建远端目标");
        assertFalse(refExists(bare(project.getId()), "refs/one-build/targets/" + target),
                "推送成功应清理本地缓存");
        assertEquals(4, taskStepRepository.findByTaskIdOrderByStepIndexAsc(second).size());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void filePathAutoPushDisabledStillWritesLocalTargetAndSkipsAuto3() throws Exception {
        Project project = new Project();
        project.setName("ap-file-" + System.nanoTime());
        project.setRepoUrl(work.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(false);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projectRepository.saveAndFlush(project);
        TriggerConfig config = config(project);
        newUserStep(config);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");
        String target = taskRepository.findById(taskId).orElseThrow().getAutoBranch();
        assertTrue(refExists(work, "refs/heads/" + target), "FILE_PATH 关闭 autoPush 仍写回本地源仓库");
        assertTrue(taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).stream()
                .noneMatch(s -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(s.getBuiltinKey())));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void unchangedTargetSkipsRemotePushButChangedSourcePushesAgain() throws Exception {
        Project project = remoteProject("ap-skip-" + System.nanoTime(), true);
        TriggerConfig config = config(project);
        newUserStep(config);

        long first = trigger(project, config);
        awaitTerminal(first, "SUCCESS");
        String target = taskRepository.findById(first).orElseThrow().getAutoBranch();
        String firstSha = revParse(remoteBare, "refs/heads/" + target);
        assertFalse(firstSha.isBlank(), "首次部署应推送远端目标分支");
        TaskStep firstAuto3 = auto3Step(first);
        assertTrue(firstAuto3.getLastBodyExcerpt().contains("已推送目标分支"), firstAuto3.getLastBodyExcerpt());

        // 目标分支已存在、来源与基准均无新提交：AUTO3 跳过远端 push
        long second = trigger(project, config);
        awaitTerminal(second, "SUCCESS");
        assertEquals(firstSha, revParse(remoteBare, "refs/heads/" + target), "无变化时远端目标分支不应变化");
        TaskStep secondAuto3 = auto3Step(second);
        assertEquals("SUCCESS", secondAuto3.getStatus());
        assertTrue(secondAuto3.getLastBodyExcerpt().contains("跳过推送"),
                "无变化时应记录跳过推送: " + secondAuto3.getLastBodyExcerpt());
        assertFalse(refExists(bare(project.getId()), "refs/one-build/targets/" + target),
                "跳过推送后应清理本地缓存");
        assertFalse(refExists(bare(project.getId()), "refs/one-build/remote-targets/" + target),
                "跳过推送后应清理远端目标比对引用");

        // 来源分支有新提交：必须重新推送，避免误跳过
        git(work, "checkout", "a1");
        Files.writeString(work.resolve("build.txt"), "from-a1-v2\n");
        git(work, "commit", "-am", "a1-v2");
        git(work, "push", remoteBare.toString(), "a1");
        git(work, "checkout", "master");

        long third = trigger(project, config);
        awaitTerminal(third, "SUCCESS");
        String thirdSha = revParse(remoteBare, "refs/heads/" + target);
        assertNotEquals(firstSha, thirdSha, "来源分支变化后应推送新的目标提交");
        TaskStep thirdAuto3 = auto3Step(third);
        assertTrue(thirdAuto3.getLastBodyExcerpt().contains("已推送目标分支"),
                thirdAuto3.getLastBodyExcerpt());
    }

    // -------- helpers

    private TaskStep auto3Step(long taskId) {
        return taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).stream()
                .filter(s -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(s.getBuiltinKey()))
                .findFirst().orElseThrow(() -> new AssertionError("缺少 AUTO3 步骤: task=" + taskId));
    }

    private String revParse(Path repo, String ref) {
        GitResult r = runner.run(repo, "rev:" + repo, "git", "rev-parse", ref);
        return r.ok() ? r.output().strip() : "";
    }

    private Project remoteProject(String name, boolean autoPush) {
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl(remoteBare.toString().replace("\\", "/"));
        project.setRepoType("GIT_HTTP");
        project.setCredentialId(null);
        project.setBaseBranch("master");
        project.setAutoPush(autoPush);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private TriggerConfig config(Project project) {
        Environment env = new Environment();
        String suffix = String.valueOf(System.nanoTime());
        env.setName("ap-env-" + suffix);
        env.setEnvKey("ap-env-" + suffix);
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

    private void newUserStep(TriggerConfig config) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(900);
        step.setStepCategory(3);
        step.setSortValue(100);
        step.setName("echo-step");
        step.setStepType("SCRIPT");
        step.setConfigJson(JSONUtil.createObj().set("command", "echo AP_OK").set("shell", "auto").toString());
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
            String status = JsonPath.read(mockMvc.perform(get("/api/tasks/" + taskId))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                    "$.data.task.status");
            if (expected.equals(status)) {
                return;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("unexpected terminal " + status + " for task " + taskId);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("task " + taskId + " timeout");
    }

    private Path bare(Long projectId) {
        return Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve(props.getGit().getRepoCacheDir()).resolve(projectId + ".git");
    }

    private boolean refExists(Path repo, String ref) {
        return runner.run(repo, "ref:" + repo, "git", "rev-parse", "--verify", "--quiet", ref).ok();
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
