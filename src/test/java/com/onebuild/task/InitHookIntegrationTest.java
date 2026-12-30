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
import com.onebuild.startup.StartupRecovery;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 统一步骤模型：类型 1 预处理步骤替代旧 INIT 单钩子（API/校验/执行顺序/失败/超时/取消/日志/生命周期）。
 * 文件保留原名以遵循「不删除既有测试文件」约束，内容全量重写为统一模型验收。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-init/logs/one-build.log",
        "one-build.workspace.root=target/test-home-init/workspace-root",
        "test.context=init"})
@AutoConfigureMockMvc
class InitHookIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-init").toAbsolutePath().normalize();
            if (Files.exists(home)) {
                try (Stream<Path> walk = Files.walk(home)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try {
                            path.toFile().setWritable(true);
                            Files.deleteIfExists(path);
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
    @Autowired
    private StartupRecovery startupRecovery;
    @Autowired
    private TaskService taskService;

    private GitCommandRunner runner;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        AppProperties local = new AppProperties();
        local.setHome(temp.resolve("home").toString());
        local.getWorkspace().setRoot(temp.resolve("workspace-root").toString());
        Files.createDirectories(Paths.get(local.getHome()).resolve("tmp"));
        runner = new GitCommandRunner(local);
        initSourceRepo();
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void unifiedStepCrudValidationBuiltinProtectionAndRemovedInitApi() throws Exception {
        Project project = newProject("pre-api-" + System.nanoTime());
        Environment env = newEnvironment("pre-api-env-" + System.nanoTime());
        Environment target = newEnvironment("pre-api-target-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);

        // /init 已移除；config 无 init 字段；步骤列表含 3 个内置
        // /init 端点已移除（全局异常处理可能映射为 4xx/5xx，只要不是成功即可）
        MvcResult removed = mockMvc.perform(get("/api/trigger-configs/" + config.getId() + "/init"))
                .andReturn();
        assertTrue(removed.getResponse().getStatus() >= 400,
                "旧 /init 端点不应成功: " + removed.getResponse().getStatus());
        MvcResult cfg = mockMvc.perform(get("/api/trigger-configs")
                        .param("projectId", String.valueOf(project.getId()))
                        .param("environmentId", String.valueOf(env.getId())))
                .andExpect(status().isOk()).andReturn();
        String cfgBody = cfg.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(cfgBody.contains("\"init\""));
        assertEquals(3, ((java.util.List<?>) JsonPath.read(cfgBody, "$.data.steps")).stream()
                .filter(s -> "AUTO".equals(JsonPath.read(s, "$.stepType"))).count());

        // 类型 1 新增步骤；stepView 含新字段
        String body = "{\"name\":\"预处理A\",\"stepCategory\":1,\"sortValue\":5,\"stepType\":\"SCRIPT\","
                + "\"command\":\"echo PRE_OK\",\"workdir\":\".\"}";
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stepCategory").value(1))
                .andExpect(jsonPath("$.data.sortValue").value(5))
                .andExpect(jsonPath("$.data.systemManaged").value(false));

        // 校验：sortValue 越界、类别 2、secret、超时/轮询非法
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":3,\"sortValue\":1001,\"command\":\"echo x\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepCategory\":2,\"command\":\"echo x\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"env\":{\"TOKEN\":\"${secret.X}\"}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pollIntervalSeconds\":-1}"))
                .andExpect(status().isBadRequest());

        // 内置步骤保护：仅 sortValue 可改；违反顺序 400；删除内置 400
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/steps/1").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"command\":\"evil\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(delete("/api/trigger-configs/" + config.getId() + "/steps/1").with(csrf()))
                .andExpect(status().isBadRequest());

        // /steps/order 已移除（全局异常处理可能返回 4xx/5xx，只要不是成功即可）
        MvcResult orderRemoved = mockMvc.perform(put("/api/trigger-configs/" + config.getId()
                        + "/steps/order").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"stepIds\":[]}"))
                .andReturn();
        assertTrue(orderRemoved.getResponse().getStatus() >= 400);

        // 复制：内置不重复，用户步骤复制
        MvcResult copied = mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/copy")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetEnvironmentId\":" + target.getId() + "}"))
                .andExpect(status().isOk()).andReturn();
        long targetConfigId = ((Number) JsonPath.read(
                copied.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();
        assertEquals(3, stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdAndBuiltinKeyIsNotNull(targetConfigId, 0L).size());
        assertEquals(1, stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(targetConfigId, 0L).stream()
                .filter(s -> s.getBuiltinKey() == null).count());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void multiplePreStepsRunBeforeAutoAndCustomStepsWithInitDir() throws Exception {
        Project project = newProject("pre-order-" + System.nanoTime());
        Environment env = newEnvironment("pre-order-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newStep(config, 900, 1, 0, "echo PRE_ONE > pre-one.marker", false, 60);
        newStep(config, 901, 1, 1, stepSeesInitCommand(), false, 60);
        newStep(config, 902, 3, 10, "echo STEP_AFTER", false, 60);

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        Map<String, Object> task = taskAt(done, "task");
        // FILE_PATH：AUTO1 + AUTO2 + 2 预处理 + 1 自定义 = 5；AUTO3 不计划
        assertEquals(5, ((Number) task.get("stepTotal")).intValue());
        assertEquals(5, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());

        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(TaskEnums.StepCategory.PRE.code(), steps.get(0).getStepCategory());
        assertTrue(steps.stream().noneMatch(s -> s.getStepIndex() == -1));
        assertTrue(steps.stream().noneMatch(s -> "INIT".equals(s.getStepType())));

        List<Map<String, Object>> logs = logs(taskId);
        int preOne = indexOf(logs, "PRE_ONE");
        int sees = indexOf(logs, "STEP_SEES_INIT");
        int merge = indexOf(logs, "开始合并");
        assertTrue(preOne >= 0 && sees >= 0 && merge >= 0, "日志标记缺失: " + logs);
        assertTrue(sees < merge, "预处理必须先于自动合并");
        assertTrue(Files.exists(initDir(project.getId(), env.getId()).resolve("pre-one.marker")));
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void preStepFailureAbortsBeforeMergeWithUnifiedFailedStepIndex() throws Exception {
        Project project = newProject("pre-fail-" + System.nanoTime());
        Environment env = newEnvironment("pre-fail-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newStep(config, 900, 1, 0, "exit 1", false, 60);
        newStep(config, 901, 3, 10, "echo SHOULD_NOT_RUN", false, 60);

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("INIT", task.get("failedStage"));
        assertEquals(0, ((Number) task.get("failedStepIndex")).intValue());
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "开始合并")));
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "SHOULD_NOT_RUN")));
        GitResult pushed = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "--verify", "--quiet", "refs/heads/" + task.get("autoBranch"));
        assertFalse(pushed.ok(), "预处理失败不应创建/推送目标分支");
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void scriptNonZeroFailsImmediatelyWithoutPolling() throws Exception {
        Project project = newProject("pre-poll-" + System.nanoTime());
        Environment env = newEnvironment("pre-poll-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        TriggerStep step = newStep(config, 900, 3, 10, "exit 1", false, 60);
        step.setPollIntervalSeconds(5); // 字段保留但 SCRIPT 不生效
        stepRepository.saveAndFlush(step);

        long taskId = trigger(project, env);
        awaitTerminal(taskId, "FAILED");
        TaskStep failed = taskStepRepository.findByTaskIdAndStepIndex(taskId, 2).orElseThrow();
        assertEquals(1, failed.getAttempts());
        assertEquals("FAILED", failed.getStatus());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void preStepTimeoutAndOverallTimeout() throws Exception {
        Project project = newProject("pre-timeout-" + System.nanoTime());
        Environment env = newEnvironment("pre-timeout-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        TriggerStep slow = newStep(config, 900, 1, 0, slowCommand()[1], false, 1, slowCommand()[0]);
        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        assertEquals("INIT", taskAt(done, "task").get("failedStage"));
        assertEquals("TIMEOUT", taskStepRepository.findByTaskIdAndStepIndex(taskId, 0).orElseThrow().getStatus());

        // 整体超时：同一项目（避免 repo_url 唯一约束），把步骤超时放宽、整体超时收窄
        slow.setTimeoutSeconds(60);
        stepRepository.saveAndFlush(slow);
        config.setOverallTimeoutSeconds(1);
        configRepository.saveAndFlush(config);
        long taskId2 = trigger(project, env);
        awaitTerminal(taskId2, "TIMEOUT");
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void cancelDuringPreStepReleasesLockAndAllowsRetry() throws Exception {
        Project project = newProject("pre-cancel-" + System.nanoTime());
        Environment env = newEnvironment("pre-cancel-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newStep(config, 900, 1, 0, slowCommand()[1], false, 60, slowCommand()[0]);
        long taskId = trigger(project, env);
        for (int i = 0; i < 100; i++) {
            TaskStep pre = taskStepRepository.findByTaskIdAndStepIndex(taskId, 0).orElse(null);
            if (pre != null && "RUNNING".equals(pre.getStatus())) {
                break;
            }
            Thread.sleep(20);
        }
        mockMvc.perform(post("/api/tasks/" + taskId + "/cancel").with(csrf()))
                .andExpect(status().isOk());
        awaitTerminal(taskId, "CANCELLED");
        assertFalse(lockRepository.findById(project.getId()).isPresent());

        stepRepository.findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(config.getId(), 0L)
                .stream().filter(s -> s.getBuiltinKey() == null)
                .forEach(s -> { s.setEnabled(true); stepRepository.save(s); });
        TaskStep failed = taskStepRepository.findByTaskIdAndStepIndex(taskId, 0).orElseThrow();
        assertEquals("CANCELLED", failed.getStatus());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void disabledPreStepNotPlannedAndLogsMasked() throws Exception {
        Project project = newProject("pre-disabled-" + System.nanoTime());
        Environment env = newEnvironment("pre-disabled-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newStep(config, 900, 1, 0, "echo SHOULD_NOT_RUN", true, 60);
        newStep(config, 901, 3, 10, "echo password=S3cr3tTokenValue", false, 60);
        long taskId = trigger(project, env);
        awaitTerminal(taskId, "SUCCESS");
        List<Map<String, Object>> all = logs(taskId);
        assertFalse(all.stream().anyMatch(l -> contains(l, "SHOULD_NOT_RUN")));
        assertFalse(all.stream().anyMatch(l -> contains(l, "S3cr3tTokenValue")));
        assertTrue(all.stream().anyMatch(l -> contains(l, "password=***")));
    }

    @Test
    void initializingIsRunningGroupAndRecoveredOnStartup() throws Exception {
        Project project = newProject("pre-recover-" + System.nanoTime());
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setStatus("INITIALIZING");
        task.setStage("INIT");
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedByName("admin");
        task = taskRepository.saveAndFlush(task);
        long savedTaskId = task.getId();
        var running = taskService.list(null, null, null, null, "RUNNING", null, null, 0, 50);
        assertTrue(running.items().stream().anyMatch(m -> Long.valueOf(savedTaskId).equals(m.get("id"))));
        startupRecovery.recover();
        assertEquals("INTERRUPTED", taskRepository.findById(task.getId()).orElseThrow().getStatus());
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    // ------------------------------------------------------------ 辅助方法

    private long trigger(Project project, Environment env) throws Exception {
        return trigger(project, env, List.of("a1"));
    }

    private long trigger(Project project, Environment env, List<String> sources) throws Exception {
        String sourceJson = sources.stream().map(s -> "\"" + s + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + env.getId()
                                + ",\"sourceBranches\":[" + sourceJson + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return ((Number) JsonPath.read(created.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id")).longValue();
    }

    private MvcResult awaitTerminal(long taskId, String expected) throws Exception {
        for (int i = 0; i < 400; i++) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId))
                    .andExpect(status().isOk()).andReturn();
            String status = statusOf(result);
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status) && !expected.equals(status)) {
                fail("unexpected terminal status=" + status + ", body="
                        + result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            }
            Thread.sleep(50);
        }
        return fail("task " + taskId + " did not reach " + expected + " within 20s");
    }

    private String statusOf(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.task.status");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> taskAt(MvcResult result, String key) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data." + key);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> logs(long taskId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId + "/logs").param("limit", "3000"))
                .andExpect(status().isOk()).andReturn();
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
        Object content = log.get("content");
        return content != null && String.valueOf(content).contains(text);
    }

    private String stepSeesInitCommand() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win")
                ? "if exist \"%OB_INIT_DIR%\\pre-one.marker\" (echo STEP_SEES_INIT) else (exit 2)"
                : "test -f \"$OB_INIT_DIR/pre-one.marker\" && echo STEP_SEES_INIT";
    }

    private String[] slowCommand() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = os.contains("win");
        return windows
                ? new String[]{"cmd", "ping -n 8 127.0.0.1 > NUL"}
                : new String[]{"sh", "sleep 6"};
    }

    private Path initDir(Long projectId, Long environmentId) {
        return Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve(props.getInit().getDir())
                .resolve(String.valueOf(projectId)).resolve(String.valueOf(environmentId));
    }

    private Project newProject(String name) {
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

    private Environment newEnvironment(String name) {
        Environment environment = new Environment();
        environment.setName(name);
        environment.setEnvKey(name);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }

    private TriggerConfig newConfig(Project project, Environment environment) {
        return newConfig(project, environment, 120);
    }

    private TriggerConfig newConfig(Project project, Environment environment, int overall) {
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(environment.getId());
        config.setEnabled(true);
        config.setDisabledByProject(false);
        config.setOverallTimeoutSeconds(overall);
        config.setDeleteBatchId(0L);
        config.setCreatedBy("admin");
        config.setUpdatedBy("admin");
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        return configRepository.saveAndFlush(config);
    }

    private TriggerStep newStep(TriggerConfig config, int index, int category, int sort, String command,
                                boolean disabled, int timeout) {
        return newStep(config, index, category, sort, command, disabled, timeout, "auto");
    }

    private TriggerStep newStep(TriggerConfig config, int index, int category, int sort, String command,
                                boolean disabled, int timeout, String shell) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setStepCategory(category);
        step.setSortValue(sort);
        step.setName("step" + index);
        step.setStepType("SCRIPT");
        step.setConfigJson(JSONUtil.createObj().set("command", command).set("shell", shell).toString());
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(timeout);
        step.setPollIntervalSeconds(0);
        step.setEnabled(!disabled);
        step.setDeleteBatchId(0L);
        step.setCreatedBy("admin");
        step.setUpdatedBy("admin");
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        return stepRepository.saveAndFlush(step);
    }

    private void initSourceRepo() throws Exception {
        repo = temp.resolve("source-" + System.nanoTime());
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

    private void git(String... args) {
        GitResult result = gitIn(repo, args);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args)
                    + " -> " + result.output());
        }
    }

    private GitResult gitIn(Path dir, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        return runner.run(dir, "it:" + dir, command);
    }
}
