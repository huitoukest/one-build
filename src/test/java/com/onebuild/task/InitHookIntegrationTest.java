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
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerInitHook;
import com.onebuild.trigger.TriggerInitHookRepository;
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
 * W3 初始化钩子 INIT 验收：配置 API/校验/生命周期、执行顺序、失败/超时/取消/恢复、日志时间线与脱敏。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-init/logs/one-build.log",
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
    private TriggerInitHookRepository initRepository;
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
        Files.createDirectories(Paths.get(local.getHome()).resolve("tmp"));
        runner = new GitCommandRunner(local);
        initSourceRepo();
    }

    // ------------------------------------------------------------ REQ-6 配置 API/生命周期

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initConfigApiCrudValidationCopyAndDelete() throws Exception {
        Project project = newProject("init-api-" + System.nanoTime());
        Environment env = newEnvironment("init-api-env-" + System.nanoTime());
        Environment target = newEnvironment("init-api-target-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);

        mockMvc.perform(get("/api/trigger-configs/" + config.getId() + "/init"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.init").value(org.hamcrest.Matchers.nullValue()));

        String body = "{\"name\":\"\",\"command\":\"echo INIT_OK\",\"shell\":\"auto\","
                + "\"workdir\":\".\",\"env\":{\"K\":\"V\"}}";
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/init").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("初始化"))
                .andExpect(jsonPath("$.data.timeoutSeconds").value(300))
                .andExpect(jsonPath("$.data.command").value("echo INIT_OK"));

        mockMvc.perform(get("/api/trigger-configs/" + config.getId() + "/init"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.init.command").value("echo INIT_OK"));
        mockMvc.perform(get("/api/trigger-configs").param("projectId", String.valueOf(project.getId()))
                        .param("environmentId", String.valueOf(env.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.init.command").value("echo INIT_OK"));

        // 校验：timeout<=0、workdir 越界、${secret.}、配置非活跃 404
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/init").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"timeoutSeconds\":0}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/init").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"timeoutSeconds\":-1}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/init").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"workdir\":\"../escape\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/trigger-configs/" + config.getId() + "/init").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"env\":{\"TOKEN\":\"${secret.X}\"}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/trigger-configs/999999/init"))
                .andExpect(status().isNotFound());

        // 复制配置携带 INIT；删除配置清理 INIT
        MvcResult copied = mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/copy")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetEnvironmentId\":" + target.getId() + "}"))
                .andExpect(status().isOk()).andReturn();
        long targetConfigId = ((Number) JsonPath.read(copied.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id")).longValue();
        assertNotNull(initRepository.findByTriggerConfigId(targetConfigId).orElse(null));

        mockMvc.perform(delete("/api/trigger-configs/" + config.getId()).with(csrf()))
                .andExpect(status().isOk());
        assertTrue(initRepository.findByTriggerConfigId(config.getId()).isEmpty());
        assertNotNull(initRepository.findByTriggerConfigId(targetConfigId).orElse(null));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void recycleRestoreKeepsInitAndPurgeRemovesRowAndDir() throws Exception {
        Project project = newProject("init-purge-" + System.nanoTime());
        Environment env = newEnvironment("init-purge-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "echo INIT_OK", "auto", 60, true);
        Path initDir = initDir(project.getId(), env.getId());
        Files.createDirectories(initDir);
        Files.writeString(initDir.resolve("init-marker.txt"), "kept\n");

        mockMvc.perform(delete("/api/projects/" + project.getId()).with(csrf()))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/projects/" + project.getId() + "/restore").with(csrf()))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/trigger-configs/" + config.getId() + "/init"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.init.command").value("echo INIT_OK"));

        mockMvc.perform(delete("/api/projects/" + project.getId()).with(csrf()))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/projects/" + project.getId() + "/purge").with(csrf()))
                .andExpect(status().isOk());
        assertTrue(initRepository.findByTriggerConfigId(config.getId()).isEmpty());
        assertFalse(Files.exists(initDir));
    }

    // ------------------------------------------------------------ REQ-7 执行编排

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initRunsBeforeMergeAndStepsAndExposesInitDir() throws Exception {
        Project project = newProject("init-order-" + System.nanoTime());
        Environment env = newEnvironment("init-order-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "echo INIT_MARKER > init-marker.txt", "auto", 60, true);
        newStep(config, 0, stepSeesInitCommand());
        newStep(config, 1, "echo STEP_TWO_MARKER");

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        Map<String, Object> task = taskAt(done, "task");

        TaskStep init = taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElseThrow();
        assertEquals("INIT", init.getStepType());
        assertEquals("SUCCESS", init.getStatus());
        assertEquals(2, ((Number) task.get("stepTotal")).intValue());
        assertEquals(3, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());

        List<Map<String, Object>> logs = logs(taskId);
        int initStart = indexOf(logs, "开始初始化钩子");
        int initSuccess = indexOf(logs, "初始化钩子成功");
        int mergeStart = indexOf(logs, "开始合并");
        int stepSees = indexOf(logs, "STEP_SEES_INIT");
        assertTrue(initStart >= 0 && initSuccess >= 0 && mergeStart >= 0 && stepSees >= 0,
                "日志标记缺失: " + logs);
        assertTrue(initStart < mergeStart && mergeStart < stepSees, "INIT 必须先于合并与业务步骤");
        assertTrue(initSuccess < mergeStart);

        Path initDir = initDir(project.getId(), env.getId());
        assertTrue(Files.exists(initDir.resolve("init-marker.txt")));
        List<Map<String, Object>> initLogs = logs(taskId, -1);
        assertFalse(initLogs.isEmpty());
        assertTrue(initLogs.stream().allMatch(l -> "INIT".equals(l.get("step"))));
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initFailureAbortsBeforeMergeAndNoBusinessSteps() throws Exception {
        Project project = newProject("init-fail-" + System.nanoTime());
        Environment env = newEnvironment("init-fail-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "exit 1", "auto", 60, true);
        newStep(config, 0, "echo SHOULD_NOT_RUN");

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("INIT", task.get("failedStage"));
        assertTrue(String.valueOf(task.get("errorMsg")).contains("初始化钩子失败"));
        assertEquals(1, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "开始合并")));
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "SHOULD_NOT_RUN")));
        GitResult pushed = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "--verify", "--quiet", "refs/heads/" + task.get("autoBranch"));
        assertFalse(pushed.ok(), "INIT 失败不应创建/推送目标分支");
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    /**
     * REQ-7 验收 2：INIT 成功后合并冲突 → 任务 CONFLICT/failed_stage=MERGE，
     * 业务步骤不执行、目标分支未推送；INIT 日志先于合并日志。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initSuccessThenMergeConflictStopsBeforeSteps() throws Exception {
        // 本地 FILE_PATH 夹具：master 上另起 conflict 分支改同一文件，与 a1 合并必冲突
        git("checkout", "-b", "conflict");
        Files.writeString(repo.resolve("build.txt"), "from-conflict\n");
        git("commit", "-am", "conflict");
        git("checkout", "master");

        Project project = newProject("init-conflict-" + System.nanoTime());
        Environment env = newEnvironment("init-conflict-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "echo INIT_CONFLICT_MARKER", "auto", 60, true);
        newStep(config, 0, "echo SHOULD_NOT_RUN");

        long taskId = trigger(project, env, List.of("a1", "conflict"));
        MvcResult done = awaitTerminal(taskId, "CONFLICT");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("CONFLICT", task.get("status"));
        assertEquals("MERGE", task.get("failedStage"));

        TaskStep init = taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElseThrow();
        assertEquals("INIT", init.getStepType());
        assertEquals("SUCCESS", init.getStatus());

        List<Map<String, Object>> logs = logs(taskId);
        int initMarker = indexOf(logs, "INIT_CONFLICT_MARKER");
        int mergeStart = indexOf(logs, "开始合并");
        assertTrue(initMarker >= 0 && mergeStart >= 0, "INIT/合并日志缺失: " + logs);
        assertTrue(initMarker < mergeStart, "INIT 必须先于合并执行");
        assertTrue(logs(taskId, -1).stream().anyMatch(l -> contains(l, "INIT_CONFLICT_MARKER")),
                "INIT 日志应带 stepIndex=-1/step=INIT");

        assertEquals(1, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size(),
                "合并冲突后不应创建业务步骤行");
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "SHOULD_NOT_RUN")));
        assertNotNull(task.get("autoBranch"));
        // MergeService 合并前先以基分支提交创建目标分支；冲突时不得再推进（保持指向基分支提交）
        GitResult autoSha = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "refs/heads/" + task.get("autoBranch"));
        GitResult baseSha = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "refs/heads/master");
        assertTrue(autoSha.ok() && baseSha.ok(), "目标分支与基分支应可解析");
        assertEquals(baseSha.output().trim(), autoSha.output().trim(),
                "合并冲突后目标分支必须仍指向基分支提交，不得推进/推送中间结果");
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initTimeoutFailsBeforeMerge() throws Exception {
        Project project = newProject("init-timeout-" + System.nanoTime());
        Environment env = newEnvironment("init-timeout-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env, 120);
        newInit(config, slowCommand()[1], slowCommand()[0], 1, true);
        newStep(config, 0, "echo SHOULD_NOT_RUN");

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("INIT", task.get("failedStage"));
        assertTrue(String.valueOf(task.get("errorMsg")).contains("初始化钩子超时"));
        assertEquals("TIMEOUT", taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElseThrow().getStatus());
        assertEquals(1, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void overallTimeoutDuringInitWritesTimeoutStageInit() throws Exception {
        Project project = newProject("init-overall-" + System.nanoTime());
        Environment env = newEnvironment("init-overall-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env, 1);
        newInit(config, slowCommand()[1], slowCommand()[0], 60, true);
        newStep(config, 0, "echo SHOULD_NOT_RUN");

        long taskId = trigger(project, env);
        MvcResult done = awaitTerminal(taskId, "TIMEOUT");
        Map<String, Object> task = taskAt(done, "task");
        assertEquals("INIT", task.get("failedStage"));
        assertEquals("TIMEOUT", taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElseThrow().getStatus());
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void cancelDuringInitReleasesLockAndAllowsRetry() throws Exception {
        Project project = newProject("init-cancel-" + System.nanoTime());
        Environment env = newEnvironment("init-cancel-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, slowCommand()[1], slowCommand()[0], 60, true);
        newStep(config, 0, "echo STEP_OK");

        long taskId = trigger(project, env);
        for (int i = 0; i < 100; i++) {
            TaskStep init = taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElse(null);
            if (init != null && "RUNNING".equals(init.getStatus())) {
                break;
            }
            Thread.sleep(20);
        }
        mockMvc.perform(post("/api/tasks/" + taskId + "/cancel").with(csrf()))
                .andExpect(status().isOk());
        MvcResult done = awaitTerminal(taskId, "CANCELLED");
        assertEquals("CANCELLED", taskAt(done, "task").get("status"));
        assertEquals("CANCELLED", taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).orElseThrow().getStatus());
        assertFalse(lockRepository.findById(project.getId()).isPresent());

        // INIT hook 改为快速成功后可立即再次触发
        newInit(config, "echo INIT_OK", "auto", 60, true);
        long retryId = trigger(project, env);
        awaitTerminal(retryId, "SUCCESS");
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void disabledInitKeepsOriginalFlow() throws Exception {
        Project project = newProject("init-disabled-" + System.nanoTime());
        Environment env = newEnvironment("init-disabled-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "echo SHOULD_NOT_RUN", "auto", 60, false);
        newStep(config, 0, "echo STEP_OK");

        long taskId = trigger(project, env);
        awaitTerminal(taskId, "SUCCESS");
        assertTrue(taskStepRepository.findByTaskIdAndStepIndex(taskId, -1).isEmpty());
        assertEquals(1, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
        assertFalse(logs(taskId).stream().anyMatch(l -> contains(l, "开始初始化钩子")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void initLogsAreMasked() throws Exception {
        Project project = newProject("init-mask-" + System.nanoTime());
        Environment env = newEnvironment("init-mask-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newInit(config, "echo password=S3cr3tTokenValue", "auto", 60, true);
        newStep(config, 0, "echo STEP_OK");

        long taskId = trigger(project, env);
        awaitTerminal(taskId, "SUCCESS");
        List<Map<String, Object>> initLogs = logs(taskId, -1);
        assertFalse(initLogs.stream().anyMatch(l -> contains(l, "S3cr3tTokenValue")));
        assertTrue(initLogs.stream().anyMatch(l -> contains(l, "password=***")));
    }

    // ------------------------------------------------------------ REQ-7 状态分组与恢复

    @Test
    void initializingIsRunningGroupAndRecoveredOnStartup() throws Exception {
        Project project = newProject("init-recover-" + System.nanoTime());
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
        assertTrue(running.items().stream().anyMatch(m -> Long.valueOf(savedTaskId).equals(m.get("id"))),
                "result=RUNNING 应包含 INITIALIZING 任务");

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

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> logs(long taskId, int stepIndex) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId + "/logs")
                        .param("stepIndex", String.valueOf(stepIndex)).param("limit", "3000"))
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
                ? "if exist \"%OB_INIT_DIR%\\init-marker.txt\" (echo STEP_SEES_INIT) else (exit 2)"
                : "test -f \"$OB_INIT_DIR/init-marker.txt\" && echo STEP_SEES_INIT";
    }

    /** 返回 {shell, command} 的慢命令，受支持平台必跑。 */
    private String[] slowCommand() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = os.contains("win");
        assertTrue(windows || os.contains("nux") || os.contains("nix")
                || os.contains("mac") || os.contains("darwin"), "不支持的平台: " + os);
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

    private void newStep(TriggerConfig config, int index, String command) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setName("step" + index);
        step.setStepType("SCRIPT");
        step.setConfigJson(JSONUtil.createObj().set("command", command).set("shell", "auto").toString());
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(60);
        step.setPollIntervalSeconds(0);
        step.setEnabled(true);
        step.setDeleteBatchId(0L);
        step.setCreatedBy("admin");
        step.setUpdatedBy("admin");
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        stepRepository.saveAndFlush(step);
    }

    private void newInit(TriggerConfig config, String command, String shell, int timeout, boolean enabled) {
        TriggerInitHook hook = initRepository.findByTriggerConfigId(config.getId())
                .orElseGet(TriggerInitHook::new);
        hook.setTriggerConfigId(config.getId());
        hook.setName("初始化");
        hook.setEnabled(enabled);
        hook.setConfigJson(JSONUtil.createObj().set("command", command).set("shell", shell).toString());
        hook.setWorkdir(".");
        hook.setEnvJson("{}");
        hook.setTimeoutSeconds(timeout);
        hook.setCreatedBy("admin");
        hook.setUpdatedBy("admin");
        hook.setCreatedAt(LocalDateTime.now());
        hook.setUpdatedAt(LocalDateTime.now());
        initRepository.saveAndFlush(hook);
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
