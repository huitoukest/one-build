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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 类型 1 预处理步骤：统一 CRUD/校验、独立初始化目录与 OB_INIT_DIR、单步测试、执行顺序（REQ-2/AC-6/7/22）。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-preprocess/logs/one-build.log",
        "one-build.workspace.root=target/test-home-preprocess/workspace-root",
        "test.context=preprocess"})
@AutoConfigureMockMvc
class PreprocessStepTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-preprocess").toAbsolutePath().normalize();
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
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void preStepCrudValidationMatchesCustomStep() throws Exception {
        TriggerConfig config = config(project("pre-crud-" + System.nanoTime()));
        String body = "{\"name\":\"%s\",\"stepCategory\":%d,\"sortValue\":%d,\"stepType\":\"SCRIPT\","
                + "\"command\":\"echo ok\",\"workdir\":\".\",\"env\":{},\"timeoutSeconds\":60,"
                + "\"pollIntervalSeconds\":2,\"enabled\":true}";
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "pre-a", 1, 10)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stepCategory").value(1))
                .andExpect(jsonPath("$.data.timeoutSeconds").value(60));
        // 类别 2 拒绝；排序值越界拒绝；secret 拒绝；workdir 越界拒绝；轮询/超时非法
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "bad", 2, 10)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(body, "bad", 1, 1001)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":1,\"env\":{\"T\":\"${secret.X}\"}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":1,\"workdir\":\"../escape\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":1,\"pollIntervalSeconds\":-1}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":1,\"timeoutSeconds\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void preStepsRunFirstInInitDirWithObInitDir() throws Exception {
        Project project = project("pre-order-" + System.nanoTime());
        TriggerConfig config = config(project);
        step(config, 900, 1, 0, markerCommand("PRE_A_MARKER", "pre-a.marker"));
        step(config, 901, 1, 1, markerCommand("PRE_B_MARKER", "pre-b.marker"));
        step(config, 902, 3, 10, seeInitCommand());

        long taskId = trigger(project, config);
        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        assertEquals("SUCCESS", JsonPath.read(done.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.task.status"));
        Path initDir = initDir(project.getId(), config.getEnvironmentId());
        assertTrue(Files.exists(initDir.resolve("pre-a.marker")));
        assertTrue(Files.exists(initDir.resolve("pre-b.marker")));
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(5, steps.size()); // 2 预处理 + AUTO1 + AUTO2 + 1 自定义
        assertEquals(List.of(1, 1, 2, 2, 3), steps.stream().map(TaskStep::getStepCategory).toList());
        List<Map<String, Object>> logs = logs(taskId);
        assertTrue(indexOf(logs, "PRE_A_MARKER") >= 0 && indexOf(logs, "PRE_B_MARKER") >= 0);
        // 预处理在合并前；读取 OB_INIT_DIR 标记的自定义步骤（类型 3）在合并后
        assertTrue(indexOf(logs, "PRE_B_MARKER") < indexOf(logs, "开始合并"));
        assertTrue(indexOf(logs, "SEE_INIT") > indexOf(logs, "开始合并"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void preStepSingleTestRunsInInitDirWithoutWorkspace() throws Exception {
        Project project = project("pre-single-" + System.nanoTime());
        TriggerConfig config = config(project);
        step(config, 900, 1, 0, markerCommand("PRE_SINGLE_OK", "pre-single.marker"));
        // 步骤索引为统一重算后的 0 基序号（预处理首步 => 0）
        MvcResult result = mockMvc.perform(post("/api/trigger-configs/" + config.getId()
                        + "/steps/0/test").with(csrf()))
                .andExpect(status().isOk()).andReturn();
        assertEquals(true, JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.success"));
        assertTrue(Files.exists(initDir(project.getId(), config.getEnvironmentId())
                .resolve("pre-single.marker")));
        // 内置步骤不支持单步测试
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps/1/test").with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void disabledPreStepIsNotPlanned() throws Exception {
        Project project = project("pre-disabled-" + System.nanoTime());
        TriggerConfig config = config(project);
        TriggerStep disabled = step(config, 900, 1, 0, "echo SHOULD_NOT_RUN");
        disabled.setEnabled(false);
        stepRepository.saveAndFlush(disabled);
        long taskId = trigger(project, config);
        awaitTerminal(taskId, "SUCCESS");
        assertTrue(logs(taskId).stream().noneMatch(l -> contains(l, "SHOULD_NOT_RUN")));
        // 停用的预处理步骤不纳入计划：FILE_PATH 仅 AUTO1 + AUTO2
        assertEquals(2, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
    }

    // -------- helpers

    private Project project(String name) {
        Project p = new Project();
        p.setName(name);
        p.setRepoUrl(repo.toString());
        p.setRepoType("FILE_PATH");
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
        env.setName("pre-env-" + suffix);
        env.setEnvKey("pre-env-" + suffix);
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

    private TriggerStep step(TriggerConfig config, int index, int category, int sort, String command) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setStepCategory(category);
        step.setSortValue(sort);
        step.setName("step" + index);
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
        return stepRepository.saveAndFlush(step);
    }

    private boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private String markerCommand(String echo, String file) {
        return windows() ? "echo " + echo + " > %OB_INIT_DIR%\\" + file
                : "echo " + echo + " > \"$OB_INIT_DIR/" + file + "\"";
    }

    private String seeInitCommand() {
        return windows()
                ? "if exist \"%OB_INIT_DIR%\\pre-a.marker\" (echo SEE_INIT) else (exit 2)"
                : "test -f \"$OB_INIT_DIR/pre-a.marker\" && echo SEE_INIT";
    }

    private Path initDir(Long projectId, Long environmentId) {
        return Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve(props.getInit().getDir())
                .resolve(String.valueOf(projectId)).resolve(String.valueOf(environmentId));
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
}
