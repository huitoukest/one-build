package com.onebuild.task;

import cn.hutool.json.JSONUtil;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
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
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 统一管线：类型 1→2(AUTO1/2/3)→3→4 顺序、统一序号/计数、类型 4 仅成功路径、MERGE 任务 AUTO 管线。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-pipeline/logs/one-build.log",
        "one-build.workspace.root=target/test-home-pipeline/workspace-root",
        "test.context=pipeline"})
@AutoConfigureMockMvc
class UnifiedStepPipelineIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-pipeline").toAbsolutePath().normalize();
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
    private TaskStepRepository taskStepRepository;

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
        Files.writeString(repo.resolve("build.txt"), "base\n");
        git("add", ".");
        git("commit", "-m", "base");
        git("checkout", "-b", "a1");
        Files.writeString(repo.resolve("build.txt"), "from-a1\n");
        git("commit", "-am", "a1");
        git("checkout", "master");
        git("checkout", "-b", "b1");
        Files.writeString(repo.resolve("build.txt"), "from-b1\n");
        git("commit", "-am", "b1");
        git("checkout", "master");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void allFourCategoriesRunInUnifiedOrder() throws Exception {
        Project project = project("pipe-order-" + System.nanoTime());
        TriggerConfig config = config(project);
        step(config, 900, 1, 0, "echo PRE_ONE");
        step(config, 901, 1, 1, "echo PRE_TWO");
        step(config, 902, 3, 10, "echo CUSTOM_ONE");
        step(config, 903, 3, 20, "echo CUSTOM_TWO");
        step(config, 904, 4, 10, "echo POST_ONE");

        long taskId = trigger(project, config, List.of("a1"));
        awaitTerminal(taskId, "SUCCESS");
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        // 2 预处理 + AUTO1 + AUTO2 + 2 自定义 + 1 结束前 = 7（FILE_PATH 不含 AUTO3）
        assertEquals(7, steps.size());
        assertEquals(List.of(1, 1, 2, 2, 3, 3, 4), steps.stream().map(TaskStep::getStepCategory).toList());
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6), steps.stream().map(TaskStep::getStepIndex).toList());
        List<Map<String, Object>> logs = logs(taskId);
        int pre = indexOf(logs, "PRE_ONE");
        int custom = indexOf(logs, "CUSTOM_ONE");
        int post = indexOf(logs, "POST_ONE");
        assertTrue(pre >= 0 && custom >= 0 && post >= 0 && pre < custom && custom < post,
                "执行顺序应为 预处理 < 自定义 < 结束前: " + logs);
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void postStepsSkippedWhenCustomStepFails() throws Exception {
        Project project = project("pipe-skip-" + System.nanoTime());
        TriggerConfig config = config(project);
        step(config, 900, 1, 0, "echo PRE_OK");
        step(config, 901, 3, 10, "exit 1");
        step(config, 902, 4, 10, "echo SHOULD_NOT_RUN");

        long taskId = trigger(project, config, List.of("a1"));
        MvcResult done = awaitTerminal(taskId, "FAILED");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("EXECUTE", task.get("failedStage"));
        // 预处理(0)、AUTO1(1)、AUTO2(2)、失败自定义(3)
        assertEquals(3, ((Number) task.get("failedStepIndex")).intValue());
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals("SKIPPED", steps.get(4).getStatus());
        assertTrue(logs(taskId).stream().noneMatch(l -> contains(l, "SHOULD_NOT_RUN")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void mergeTaskRunsAutoPipelineAndEndsMerged() throws Exception {
        Project project = project("pipe-merge-" + System.nanoTime());
        MvcResult created = mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk()).andReturn();
        long taskId = ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();
        awaitTerminal(taskId, "MERGED");
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(2, steps.size()); // AUTO1 + AUTO2（FILE_PATH 无 AUTO3，不做工作空间准备）
        assertTrue(steps.stream().allMatch(s -> "AUTO".equals(s.getStepType())));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void triggerAuto2ConflictEndsConflictAndSkipsDownstream() throws Exception {
        // 防“两支相同”回归：CONFLICT 与 FAILED 必须是不同终态
        assertNotEquals(TaskEnums.StepStatus.FAILED.name(), TaskEnums.TaskStatus.CONFLICT.name(),
                "CONFLICT 与 FAILED 必须是不同的终态，防止 AUTO2 三元两支写成同一值");

        Project project = project("pipe-conflict-" + System.nanoTime());
        TriggerConfig config = config(project);
        step(config, 902, 3, 10, "echo CUSTOM_SHOULD_NOT_RUN");
        step(config, 903, 4, 10, "echo POST_SHOULD_NOT_RUN");

        // a1 与 b1 都改 build.txt 同一行 → AUTO2 合并冲突
        long taskId = trigger(project, config, List.of("a1", "b1"));
        MvcResult done = awaitTerminal(taskId, "CONFLICT");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("CONFLICT", task.get("status"));
        assertEquals("MERGE", task.get("failedStage"));
        assertEquals(1, ((Number) task.get("failedStepIndex")).intValue()); // AUTO1=0, AUTO2=1
        assertEquals("合并冲突", task.get("message"));
        assertTrue(String.valueOf(task.get("errorMsg")).contains("合并冲突"));
        assertEquals("b1", task.get("conflictBranch"), "应标记冲突来源分支 b1");
        assertTrue(String.valueOf(task.get("errorMsg")).contains("冲突分支 b1"),
                "冲突信息应包含冲突分支: " + task.get("errorMsg"));
        assertNotNull(task.get("autoCommitSha"), "应记录冲突前已合入状态的提交");

        // AUTO1(0) / AUTO2(1) / CUSTOM(2) / POST(3)：冲突后下游全部 SKIPPED
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(4, steps.size());
        assertEquals(BuiltinStepKeys.AUTO_MERGE_LOCAL, steps.get(1).getBuiltinKey());
        // task_step.step_status 无 CONFLICT 值：冲突行按规格记 FAILED（design §4.2 行193 / req §REQ-5）
        assertEquals("FAILED", steps.get(1).getStatus());
        assertEquals("SKIPPED", steps.get(2).getStatus());
        assertEquals("SKIPPED", steps.get(3).getStatus());

        // 冲突保留：目标分支本地（FILE_PATH 源仓库）为已合入 a1、停在 b1 之前的状态，不准备工作空间
        String autoBranch = (String) task.get("autoBranch");
        assertNotNull(autoBranch);
        assertEquals(0, gitExit("show-ref", "--verify", "--quiet", "refs/heads/" + autoBranch),
                "冲突应保留已合入来源的目标分支");
        assertEquals(0, gitExit("merge-base", "--is-ancestor", "refs/heads/a1",
                "refs/heads/" + autoBranch), "目标分支应包含已合入的 a1");
        assertNotEquals(0, gitExit("merge-base", "--is-ancestor", "refs/heads/b1",
                "refs/heads/" + autoBranch), "目标分支不应包含冲突分支 b1");
        assertEquals(task.get("autoCommitSha"), gitOutput("rev-parse", "refs/heads/" + autoBranch));
        List<Map<String, Object>> logs = logs(taskId);
        assertTrue(logs.stream().anyMatch(l -> contains(l, "[PARTIAL] 目标分支已保留冲突分支 b1")),
                "冲突日志应说明目标分支停在冲突分支之前");
        // AUTO2 摘要只含冲突信息，不含工作空间准备（AUTO1 也会记“工作空间就绪”，需按步骤区分）
        String auto2Excerpt = steps.get(1).getLastBodyExcerpt();
        assertNotNull(auto2Excerpt);
        assertTrue(auto2Excerpt.contains("[CONFLICT]"), "AUTO2 应记录冲突摘要");
        assertTrue(!auto2Excerpt.contains("工作空间"), "冲突不应执行工作空间准备");
        assertTrue(logs.stream().noneMatch(l -> contains(l, "SHOULD_NOT_RUN")), "下游步骤不应执行");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void mergeTaskAuto2ConflictEndsConflict() throws Exception {
        Project project = project("pipe-merge-conflict-" + System.nanoTime());
        MvcResult created = mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"sourceBranches\":[\"a1\",\"b1\"]}"))
                .andExpect(status().isOk()).andReturn();
        long taskId = ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();

        MvcResult done = awaitTerminal(taskId, "CONFLICT");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("CONFLICT", task.get("status"));
        assertEquals("MERGE", task.get("failedStage"));
        assertEquals(1, ((Number) task.get("failedStepIndex")).intValue()); // AUTO1=0, AUTO2=1
        assertEquals("b1", task.get("conflictBranch"));

        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(2, steps.size()); // AUTO1 + AUTO2
        assertEquals(BuiltinStepKeys.AUTO_MERGE_LOCAL, steps.get(1).getBuiltinKey());
        assertEquals("FAILED", steps.get(1).getStatus()); // 冲突按规格 task_step 记 FAILED
    }

    // -------- helpers

    private Project project(String name) {
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl(repo.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private TriggerConfig config(Project project) {
        Environment env = new Environment();
        String suffix = String.valueOf(System.nanoTime());
        env.setName("pipe-env-" + suffix);
        env.setEnvKey("pipe-env-" + suffix);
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

    private void step(TriggerConfig config, int index, int category, int sort, String command) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setStepCategory(category);
        step.setSortValue(sort);
        step.setName(command);
        step.setStepType("SCRIPT");
        step.setConfigJson(JSONUtil.createObj().set("command", command).set("shell", "auto").toString());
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

    private long trigger(Project project, TriggerConfig config, List<String> sources) throws Exception {
        String src = sources.stream().map(s -> "\"" + s + "\"")
                .reduce((a, b) -> a + "," + b).orElse("");
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + config.getEnvironmentId()
                                + ",\"sourceBranches\":[" + src + "]}"))
                .andExpect(status().isOk()).andReturn();
        return ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();
    }

    private MvcResult awaitTerminal(long taskId, String expected) throws Exception {
        for (int i = 0; i < 300; i++) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId)).andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                    "$.data.task.status");
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("unexpected terminal " + status);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timeout task " + taskId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> taskAt(MvcResult result, String key) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data." + key);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> logs(long taskId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId + "/logs").param("limit", "3000"))
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
    }

    private int indexOf(List<Map<String, Object>> logs, String text) {
        for (int i = 0; i < logs.size(); i++) {
            if (contains(logs.get(i), text)) {
                return i;
            }
        }
        return -1;
    }

    private boolean contains(Map<String, Object> log, String text) {
        Object c = log.get("content");
        return c != null && String.valueOf(c).contains(text);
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

    private int gitExit(String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        return runner.run(repo, "it:" + repo, cmd).exitCode();
    }

    private String gitOutput(String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        GitResult result = runner.run(repo, "it:" + repo, cmd);
        if (!result.ok()) {
            throw new IllegalStateException("git failed: " + result.output());
        }
        return result.output().strip();
    }
}
