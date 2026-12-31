package com.onebuild;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.startup.StartupRecovery;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.ProjectLockService;
import com.onebuild.task.TaskEnums;
import com.onebuild.task.TaskQueueService;
import com.onebuild.task.TaskTerminalEvent;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerHistoryRepository;
import com.onebuild.triggerrule.TriggerRuleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sprint 2.8：项目级互斥 + 按项目 FIFO 队列 + 参数化手动触发与统一脱敏。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint28/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint28/workspace-root",
        "one-build.task.queue-retry-millis=60000",
        "test.context=sprint28"})
@AutoConfigureMockMvc
@WithMockUser(username = "admin", roles = "SUPER_ADMIN")
class Sprint28QueueAndTriggerParamsIntegrationTest {

    private static final Set<String> TERMINAL = TaskEnums.TERMINAL_STATUSES;

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint28").toAbsolutePath().normalize();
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
    private ObjectMapper objectMapper;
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
    private ProjectLockRepository lockRepository;
    @Autowired
    private ProjectLockService projectLockService;
    @Autowired
    private TriggerRuleService ruleService;
    @Autowired
    private TriggerTokenService tokenService;
    @Autowired
    private TriggerHistoryRepository historyRepository;
    @Autowired
    private TaskQueueService taskQueueService;
    @Autowired
    private StartupRecovery startupRecovery;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private AppProperties props;

    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        AppProperties local = new AppProperties();
        local.setHome(temp.resolve("home").toString());
        Files.createDirectories(Paths.get(local.getHome()).resolve("tmp"));
        GitCommandRunner runner = new GitCommandRunner(local);
        repo = temp.resolve("source-" + System.nanoTime());
        Files.createDirectories(repo);
        git(repo, runner, "init", "-b", "master", ".");
        git(repo, runner, "config", "user.email", "it@local");
        git(repo, runner, "config", "user.name", "it");
        Files.writeString(repo.resolve("build.txt"), "base\n");
        git(repo, runner, "add", ".");
        git(repo, runner, "commit", "-m", "base");
        git(repo, runner, "checkout", "-b", "feature/a");
        Files.writeString(repo.resolve("feature.txt"), "feature\n");
        git(repo, runner, "add", ".");
        git(repo, runner, "commit", "-m", "feature/a");
        git(repo, runner, "checkout", "master");
    }

    /** a) 同入口活跃 → 409 PROJECT_BUSY / BUSY_SKIPPED；假锁仍 409 兼容。 */
    @Test
    void sameEntranceBlocksManualOpenApiWebhookAndFakeLock() throws Exception {
        Project project = newProject("s28-busy");
        Environment envA = newEnvironment("s28-envA");
        newConfig(project, envA, "echo ok");
        MergeTask running = insertRunningTask(project, envA, "EXECUTING", "worker");

        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", project.getId(),
                                "environmentId", envA.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.data.taskId").value(running.getId()))
                .andExpect(jsonPath("$.data.operator").value("worker"))
                .andExpect(jsonPath("$.data.environmentId").value(envA.getId()))
                .andExpect(jsonPath("$.data.status").value("EXECUTING"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("项目正在部署")));
        assertEquals(1, tasksOf(project.getId()).size(), "同入口忙碌不得创建新任务");

        String token = tokenService.create("s28-token-" + System.nanoTime(), "GLOBAL", null, null)
                .get("token").toString();
        Map<String, Object> rule = ruleService.create(new TriggerRuleService.RuleInput(
                "s28-rule-" + System.nanoTime(), envA.getId(), project.getId(), List.of(),
                "PUSH", "feature/*", null, null, null, null, true));
        String ruleId = String.valueOf(rule.get("id"));

        // 开放 API 同入口 → BUSY_SKIPPED，不建任务
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + token)
                        .content(json(Map.of("ruleId", ruleId, "projectId", project.getId(),
                                "branch", "feature/a", "actor", "ci", "params", Map.of("k", "v")))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.data.status").value("BUSY_SKIPPED"));
        assertEquals(1, tasksOf(project.getId()).size());
        assertTrue(historyRepository.findAll().stream()
                .anyMatch(h -> Long.parseLong(ruleId) == (h.getRuleId() == null ? -1L : h.getRuleId())
                        && "BUSY_SKIPPED".equals(h.getResult())));

        // 通用 Webhook 同入口 → BUSY_SKIPPED，不建任务
        Map<String, Object> generic = new LinkedHashMap<>();
        generic.put("projectId", project.getId());
        generic.put("eventType", "PUSH");
        generic.put("branch", "feature/a");
        generic.put("deliveryId", "s28-wh-" + System.nanoTime());
        generic.put("params", Map.of("k", "v"));
        mockMvc.perform(post("/api/webhooks/generic").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + token)
                        .content(json(generic)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.data.status").value("BUSY_SKIPPED"));
        assertEquals(1, tasksOf(project.getId()).size());

        // 假锁（taskId 不存在）→ 409 PROJECT_BUSY 且 data.taskId 保留锁值
        Project fakeProject = newProject("s28-fakelock",
                repo.toString() + "-unused-" + System.nanoTime());
        Environment fakeEnv = newEnvironment("s28-fakeEnv");
        newConfig(fakeProject, fakeEnv, "echo ok");
        ProjectLock fake = new ProjectLock();
        fake.setProjectId(fakeProject.getId());
        fake.setTaskId(888888L);
        fake.setAcquiredBy(0L);
        fake.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(fake);
        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", fakeProject.getId(),
                                "environmentId", fakeEnv.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.data.taskId").value(888888));
        assertTrue(tasksOf(fakeProject.getId()).isEmpty());
    }

    /** b/c) 不同入口 FIFO 排队、去重、位置可见性、取消排队与终态提升执行。 */
    @Test
    void differentEntranceQueuesFifoCancelAndPromotesOnTerminal() throws Exception {
        Project project = newProject("s28-fifo");
        Environment envA = newEnvironment("s28-a");
        Environment envB = newEnvironment("s28-b");
        Environment envC = newEnvironment("s28-c");
        newConfig(project, envA, "echo ok");
        newConfig(project, envB, "echo ok");
        newConfig(project, envC, "echo ok");
        MergeTask running = insertRunningTask(project, envA, "EXECUTING", "worker");

        MvcResult q1Result = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", project.getId(),
                                "environmentId", envB.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.queuePosition").value(1))
                .andReturn();
        long q1Id = idOf(q1Result);

        MvcResult q2Result = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", project.getId(),
                                "environmentId", envC.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.queuePosition").value(2))
                .andReturn();
        long q2Id = idOf(q2Result);
        assertTrue(q1Id < q2Id, "FIFO 入队顺序应按 id 递增");

        // 同入口已有 QUEUED → 409
        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", project.getId(),
                                "environmentId", envB.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.data.taskId").value(q1Id))
                .andExpect(jsonPath("$.data.queued").value(true));

        // 项目可用性 / 详情 / 任务列表 RUNNING 分组可见排队
        mockMvc.perform(get("/api/projects/" + project.getId() + "/availability"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.busy").value(true))
                .andExpect(jsonPath("$.data.taskId").value(running.getId()))
                .andExpect(jsonPath("$.data.queuedCount").value(2))
                .andExpect(jsonPath("$.data.queued.length()").value(2))
                .andExpect(jsonPath("$.data.queued[0].taskId").value(q1Id))
                .andExpect(jsonPath("$.data.queued[0].queuePosition").value(1))
                .andExpect(jsonPath("$.data.queued[1].taskId").value(q2Id))
                .andExpect(jsonPath("$.data.queued[1].queuePosition").value(2));
        mockMvc.perform(get("/api/projects/" + project.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.busy").value(true))
                .andExpect(jsonPath("$.data.queuedCount").value(2));
        mockMvc.perform(get("/api/tasks").param("projectId", String.valueOf(project.getId()))
                        .param("result", "RUNNING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].status", org.hamcrest.Matchers.hasItem("QUEUED")));
        mockMvc.perform(get("/api/tasks/" + q1Id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.queuePosition").value(1));

        // 取消排队任务：仅该任务 CANCELLED，运行任务与锁不变
        mockMvc.perform(post("/api/tasks/" + q2Id + "/cancel").with(csrf()))
                .andExpect(status().isOk());
        assertEquals("CANCELLED", taskRepository.findById(q2Id).orElseThrow().getStatus());
        assertEquals("已取消（排队中）", taskRepository.findById(q2Id).orElseThrow().getMessage());
        assertEquals("EXECUTING", taskRepository.findById(running.getId()).orElseThrow().getStatus());
        assertEquals(running.getId(), lockRepository.findById(project.getId()).orElseThrow().getTaskId());

        // 模拟运行任务终态释放锁，发布终态事件 → 队头提升并真实执行成功
        finishRunningTask(project, running);
        eventPublisher.publishEvent(new TaskTerminalEvent(running.getId(), project.getId()));

        MvcResult done = awaitTask(q1Id, "SUCCESS", 20000);
        assertEquals("SUCCESS", JsonPath.read(done.getResponse().getContentAsString(), "$.data.task.status"));
        assertNull(JsonPath.read(done.getResponse().getContentAsString(), "$.data.task.queuePosition"));
        assertTrue(lockRepository.findById(project.getId()).isEmpty(), "任务成功后应释放项目锁");
        assertEquals("CANCELLED", taskRepository.findById(q2Id).orElseThrow().getStatus());
    }

    /** c) 定时重试/启动恢复：运行中→INTERRUPTED、QUEUED 保留并恢复调度；retryQueued 兜底提升。 */
    @Test
    void startupRecoveryPreservesQueuedAndRetryDispatchesHead() throws Exception {
        Project project = newProject("s28-recovery");
        Environment envA = newEnvironment("s28-recA");
        Environment envB = newEnvironment("s28-recB");
        newConfig(project, envA, "echo ok");
        newConfig(project, envB, "echo ok");
        MergeTask interrupted = insertRunningTask(project, envA, "EXECUTING", "worker");

        long queuedId = idOf(mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectId", project.getId(),
                                "environmentId", envB.getId(), "sourceBranches", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andReturn());

        startupRecovery.recover();

        assertEquals("INTERRUPTED", taskRepository.findById(interrupted.getId()).orElseThrow().getStatus());
        lockRepository.findById(project.getId()).ifPresent(lock ->
                assertEquals(queuedId, lock.getTaskId(), "恢复后项目锁只能由被提升的队列任务持有"));
        MvcResult done = awaitTask(queuedId, "SUCCESS", 20000);
        assertEquals("SUCCESS", JsonPath.read(done.getResponse().getContentAsString(), "$.data.task.status"));

        // retryQueued：保留的 QUEUED 任务在无锁/无运行中任务时由定时兜底提升
        Project retryProject = newProject("s28-retry");
        Environment env = newEnvironment("s28-retryEnv");
        newConfig(retryProject, env, "echo ok");
        MergeTask queued = new MergeTask();
        queued.setTaskType("TRIGGER");
        queued.setProjectId(retryProject.getId());
        queued.setEnvironmentId(env.getId());
        queued.setStatus("QUEUED");
        queued.setBaseBranch("master");
        queued.setAutoBranch("master");
        queued.setSourceBranches("");
        queued.setCreatedAt(LocalDateTime.now());
        queued.setCreatedByName("admin");
        queued = taskRepository.saveAndFlush(queued);
        taskQueueService.retryQueued();
        awaitTask(queued.getId(), "SUCCESS", 20000);
    }

    /** f) 手动触发参数规范化/脱敏、原文入库、OB_TRIGGER_PARAMS 注入与非法参数 400。 */
    @Test
    void manualParamsMaskedInApiRawInDbAndInjectedToScript() throws Exception {
        Project project = newProject("s28-params");
        Environment env = newEnvironment("s28-paramsEnv");
        String var = System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "%OB_TRIGGER_PARAMS%" : "$OB_TRIGGER_PARAMS";
        newConfig(project, env, "echo PARAMS=" + var);

        String body = "{\"projectId\":" + project.getId() + ",\"environmentId\":" + env.getId()
                + ",\"sourceBranches\":[],\"params\":{\"version\":\"1.2.3\","
                + "\"token\":\"s3cret\",\"nested\":{\"password\":\"p\"}}}";
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.triggerSource").value("MANUAL"))
                .andExpect(jsonPath("$.data.triggerActor").value("admin"))
                .andExpect(jsonPath("$.data.triggerParams", containsString("\"version\":\"1.2.3\"")))
                .andExpect(jsonPath("$.data.triggerParams", containsString("\"token\":\"******\"")))
                .andExpect(jsonPath("$.data.triggerParams", containsString("\"password\":\"******\"")))
                .andExpect(jsonPath("$.data.queuePosition").value(org.hamcrest.Matchers.nullValue()))
                .andReturn();
        long taskId = idOf(created);
        String responseText = created.getResponse().getContentAsString();
        assertFalse(responseText.contains("s3cret"), "API 响应不得泄露触发参数原文");

        MergeTask stored = taskRepository.findById(taskId).orElseThrow();
        assertNotNull(stored.getTriggerParams());
        assertTrue(stored.getTriggerParams().contains("s3cret"), "数据库应保留原文供 OB_TRIGGER_PARAMS 注入");
        assertTrue(stored.getTriggerParams().contains("\"password\":\"p\""));

        awaitTask(taskId, "SUCCESS", 20000);
        String logs = mockMvc.perform(get("/api/tasks/" + taskId + "/logs"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(logs.contains("1.2.3"), "脚本应收到 OB_TRIGGER_PARAMS 原文: " + logs);
        assertFalse(logs.contains("s3cret"), "日志不得泄露触发参数原文");

        long countBefore = tasksOf(project.getId()).size();
        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":" + env.getId()
                                + ",\"sourceBranches\":[],\"params\":[1,2]}"))
                .andExpect(status().isBadRequest());
        String huge = "a".repeat(8193);
        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":" + env.getId()
                                + ",\"sourceBranches\":[],\"params\":{\"k\":\"" + huge + "\"}}"))
                .andExpect(status().isBadRequest());
        assertEquals(countBefore, tasksOf(project.getId()).size(), "非法参数不得创建任务");
    }

    /** f) 开放 API / 通用 Webhook 参数统一校验与脱敏视图。 */
    @Test
    void openApiAndGenericWebhookValidateAndMaskParams() throws Exception {
        Project project = newProject("s28-trigger-params");
        Environment env = newEnvironment("s28-triggerEnv");
        newConfig(project, env, "echo ok");
        String token = tokenService.create("s28-tp-" + System.nanoTime(), "GLOBAL", null, null)
                .get("token").toString();
        Map<String, Object> rule = ruleService.create(new TriggerRuleService.RuleInput(
                "s28-tp-rule-" + System.nanoTime(), env.getId(), project.getId(), List.of(),
                "PUSH", "feature/*", null, null, null, null, true));
        String ruleId = String.valueOf(rule.get("id"));

        // 开放 API 非法数组 → 400 + ERROR 历史
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + token)
                        .content(json(Map.of("ruleId", ruleId, "projectId", project.getId(),
                                "branch", "feature/a", "params", List.of(1, 2)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        assertTrue(historyRepository.findAll().stream().anyMatch(h ->
                "ERROR".equals(h.getResult()) && h.getErrorMsg() != null
                        && h.getErrorMsg().contains("JSON 对象")));
        assertTrue(tasksOf(project.getId()).isEmpty());

        // 通用 Webhook 非法数组 → 400 + ERROR 历史
        Map<String, Object> badGeneric = new LinkedHashMap<>();
        badGeneric.put("projectId", project.getId());
        badGeneric.put("eventType", "PUSH");
        badGeneric.put("branch", "feature/a");
        badGeneric.put("deliveryId", "s28-bad-" + System.nanoTime());
        badGeneric.put("params", List.of("bad"));
        mockMvc.perform(post("/api/webhooks/generic").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + token)
                        .content(json(badGeneric)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        assertTrue(tasksOf(project.getId()).isEmpty());

        // 合法参数：DB 原文、详情/列表脱敏、历史不含原文
        long openTaskId = ((Number) JsonPath.read(mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + token)
                        .content(json(Map.of("ruleId", ruleId, "projectId", project.getId(),
                                "branch", "feature/a", "params",
                                Map.of("changeId", "CHG-28", "token", "sec-open")))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andReturn().getResponse().getContentAsString(), "$.data.taskId")).longValue();
        assertTrue(taskRepository.findById(openTaskId).orElseThrow().getTriggerParams().contains("sec-open"));
        mockMvc.perform(get("/api/tasks/" + openTaskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.triggerParams", containsString("\"changeId\":\"CHG-28\"")))
                .andExpect(jsonPath("$.data.task.triggerParams", containsString("\"token\":\"******\"")));
        assertFalse(historyRepository.findAll().stream()
                .anyMatch(h -> h.getEventSummary() != null && h.getEventSummary().contains("sec-open")));
        awaitTask(openTaskId, "SUCCESS", 20000);

        Map<String, Object> goodGeneric = new LinkedHashMap<>();
        goodGeneric.put("projectId", project.getId());
        goodGeneric.put("eventType", "PUSH");
        goodGeneric.put("branch", "feature/a");
        goodGeneric.put("deliveryId", "s28-good-" + System.nanoTime());
        goodGeneric.put("params", Map.of("changeId", "CHG-WH", "apiKey", "sec-wh"));
        long whTaskId = ((Number) JsonPath.read(mockMvc.perform(
                        post("/api/webhooks/generic").contentType(MediaType.APPLICATION_JSON)
                                .header("Authorization", "Bearer " + token)
                                .content(json(goodGeneric)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andReturn().getResponse().getContentAsString(), "$.data.history.taskId")).longValue();
        assertTrue(taskRepository.findById(whTaskId).orElseThrow().getTriggerParams().contains("sec-wh"));
        mockMvc.perform(get("/api/tasks/" + whTaskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.triggerParams", containsString("\"changeId\":\"CHG-WH\"")))
                .andExpect(jsonPath("$.data.task.triggerParams", containsString("\"apiKey\":\"******\"")));
        awaitTask(whTaskId, "SUCCESS", 20000);
    }

    /** 队列上限、项目编辑/删除/单步测试忙碌判断、强制取消排队任务。 */
    @Test
    void queueLimitAndBusyGuardsAndForceCancelQueued() throws Exception {
        int originalLimit = props.getTask().getProjectQueueLimit();
        props.getTask().setProjectQueueLimit(1);
        try {
            Project project = newProject("s28-limit");
            Environment envA = newEnvironment("s28-lA");
            Environment envB = newEnvironment("s28-lB");
            Environment envC = newEnvironment("s28-lC");
            TriggerConfig configA = newConfig(project, envA, "echo ok");
            newConfig(project, envB, "echo ok");
            newConfig(project, envC, "echo ok");
            MergeTask running = insertRunningTask(project, envA, "EXECUTING", "worker");

            long queuedId = idOf(mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("projectId", project.getId(),
                                    "environmentId", envB.getId(), "sourceBranches", List.of()))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andReturn());

            mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("projectId", project.getId(),
                                    "environmentId", envC.getId(), "sourceBranches", List.of()))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(4014))
                    .andExpect(jsonPath("$.data.queuedCount").value(1))
                    .andExpect(jsonPath("$.data.limit").value(1));

            // 忙碌（含 QUEUED）时项目编辑/删除/单步测试均 409 PROJECT_BUSY
            mockMvc.perform(put("/api/projects/" + project.getId()).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("name", project.getName(),
                                    "repoUrl", project.getRepoUrl(), "repoType", "FILE_PATH",
                                    "baseBranch", "main"))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(4001));
            mockMvc.perform(delete("/api/projects/" + project.getId()).with(csrf()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(4001));
            mockMvc.perform(post("/api/trigger-configs/" + configA.getId() + "/steps/3/test").with(csrf()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(4001));

            // 强制取消排队任务：仅该任务终态，不改变运行任务锁
            mockMvc.perform(post("/api/tasks/" + queuedId + "/force-cancel").with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"发布窗口取消\"}"))
                    .andExpect(status().isOk());
            assertEquals("CANCELLED", taskRepository.findById(queuedId).orElseThrow().getStatus());
            assertEquals("EXECUTING", taskRepository.findById(running.getId()).orElseThrow().getStatus());
            assertEquals(running.getId(), lockRepository.findById(project.getId()).orElseThrow().getTaskId());
        } finally {
            props.getTask().setProjectQueueLimit(originalLimit);
        }
    }

    // ------------------------------------------------------------------ helpers

    private long idOf(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.data.id")).longValue();
    }

    private MvcResult awaitTask(long taskId, String expected, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId))
                    .andExpect(status().isOk()).andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(), "$.data.task.status");
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("task " + taskId + " reached " + status + " instead of " + expected
                        + ": " + result.getResponse().getContentAsString());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("task " + taskId + " did not reach " + expected + " within " + timeoutMillis + "ms");
    }

    private List<MergeTask> tasksOf(Long projectId) {
        return taskRepository.findAll().stream().filter(t -> projectId.equals(t.getProjectId())).toList();
    }

    private MergeTask insertRunningTask(Project project, Environment env, String status, String actor) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setEnvironmentId(env.getId());
        task.setBaseBranch("master");
        task.setStatus(status);
        task.setCreatedAt(LocalDateTime.now());
        task.setStartedAt(LocalDateTime.now());
        task.setCreatedByName(actor);
        task = taskRepository.saveAndFlush(task);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(project.getId());
        lock.setTaskId(task.getId());
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        return task;
    }

    private void finishRunningTask(Project project, MergeTask running) {
        running.setStatus("SUCCESS");
        running.setFinishedAt(LocalDateTime.now());
        taskRepository.saveAndFlush(running);
        projectLockService.release(project.getId(), running.getId());
    }

    private Project newProject(String name) throws Exception {
        return newProject(name, copyRepo().toString());
    }

    /** 为每个项目复制独立 git 仓库，满足 project.repo_url 唯一约束且可直接执行任务。 */
    private Path copyRepo() throws Exception {
        Path target = temp.resolve("repo-" + System.nanoTime());
        try (Stream<Path> walk = Files.walk(repo)) {
            for (Path source : walk.toList()) {
                Path destination = target.resolve(repo.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(source, destination);
                }
            }
        }
        return target;
    }

    private Project newProject(String name, String repoUrl) {
        Project project = new Project();
        project.setName(name + "-" + System.nanoTime());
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

    private Environment newEnvironment(String name) {
        Environment environment = new Environment();
        environment.setName(name + "-" + System.nanoTime());
        environment.setEnvKey("key-" + System.nanoTime());
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }

    private TriggerConfig newConfig(Project project, Environment environment, String command) throws Exception {
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(environment.getId());
        config.setEnabled(true);
        config.setDisabledByProject(false);
        config.setOverallTimeoutSeconds(120);
        config.setDeleteBatchId(0L);
        config.setCreatedBy("admin");
        config.setUpdatedBy("admin");
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.saveAndFlush(config);

        TriggerStep custom = new TriggerStep();
        custom.setTriggerConfigId(config.getId());
        custom.setStepIndex(2);
        custom.setStepCategory(3);
        custom.setSortValue(25);
        custom.setName("step0");
        custom.setStepType("SCRIPT");
        custom.setConfigJson(json(Map.of("command", command, "shell", "auto")));
        custom.setWorkdir(".");
        custom.setEnvJson("{}");
        custom.setTimeoutSeconds(60);
        custom.setPollIntervalSeconds(0);
        custom.setEnabled(true);
        custom.setDeleteBatchId(0L);
        custom.setCreatedBy("admin");
        custom.setUpdatedBy("admin");
        custom.setCreatedAt(LocalDateTime.now());
        custom.setUpdatedAt(LocalDateTime.now());
        stepRepository.saveAndFlush(custom);
        return config;
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    private static void git(Path dir, GitCommandRunner runner, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        GitResult result = runner.run(dir, "s28-init", command);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
    }
}
