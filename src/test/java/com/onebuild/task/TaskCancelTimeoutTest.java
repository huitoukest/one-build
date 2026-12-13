package com.onebuild.task;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.exec.ScriptExecutor;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.git.MergeOutcome;
import com.onebuild.git.MergeService;
import com.onebuild.git.WorkspaceService;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 取消与整体超时贯穿 MERGE/PREPARE，以及执行期轮询/单步 deadline 的量化验收。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-canceltimeout/logs/one-build.log",
        "test.context=canceltimeout"})
@AutoConfigureMockMvc
class TaskCancelTimeoutTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-canceltimeout").toAbsolutePath().normalize();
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
    private TaskOrchestrator orchestrator;
    @Autowired
    private ProjectLockRepository lockRepository;

    @MockBean
    private MergeService mergeService;
    @MockBean
    private WorkspaceService workspaceService;
    @MockBean
    private ScriptExecutor scriptExecutor;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(temp.resolve("ws"));
        when(mergeService.merge(anyLong(), any(), anyList(), anyString(), any(), anyLong()))
                .thenReturn(successOutcome());
        when(workspaceService.prepare(any(), anyString(), any(), any(), anyLong()))
                .thenReturn(temp.resolve("ws"));
        when(scriptExecutor.runOnce(any(), anyLong(), any(), anyString(), anyString(), anyString(),
                anyLong(), any()))
                .thenReturn(new ScriptExecutor.AttemptResult(0, false, false, "ok"));
    }

    /**
     * B1 真实进程：预置取消标记后直接调用 GitCommandRunner overload，立即返回 ABORT_EXIT_CODE。
     */
    @Test
    void gitCommandRunnerPreCancelledCommandAbortsWithinTwoSeconds() {
        String[] command = slowCommand();
        TaskRuntime runtime = new TaskRuntime();
        GitCommandRunner runner = new GitCommandRunner(new AppProperties(), runtime);
        Long taskId = 701L;
        runtime.markCancel(taskId);

        long start = System.currentTimeMillis();
        GitResult result = runner.run(null, "cancel-pre:" + taskId, taskId,
                () -> runtime.isCancelled(taskId), 0L, command);
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(GitCommandRunner.ABORT_EXIT_CODE, result.exitCode(), result.output());
        assertTrue(elapsed <= 2000, "预置取消返回耗时 " + elapsed + "ms");
        runtime.clear(taskId);
    }

    /**
     * B1 真实进程：运行中取消触发真实进程树终止，从取消到返回 ≤2s 且返回 ABORT_EXIT_CODE。
     */
    @Test
    void gitCommandRunnerCancelKillsRunningProcessWithinTwoSeconds() throws Exception {
        String[] command = slowCommand();
        CountDownLatch started = new CountDownLatch(1);
        TaskRuntime runtime = new TaskRuntime() {
            @Override
            public void register(Long id, Process process) {
                super.register(id, process);
                started.countDown();
            }
        };
        GitCommandRunner runner = new GitCommandRunner(new AppProperties(), runtime);
        Long taskId = 702L;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<GitResult> future = executor.submit(() -> runner.run(null,
                    "cancel-running:" + taskId, taskId, () -> runtime.isCancelled(taskId), 0L, command));
            assertTrue(started.await(5, TimeUnit.SECONDS), "慢进程未启动，无法验证真实取消");
            long cancelStart = System.currentTimeMillis();
            runtime.markCancel(taskId);
            GitResult result = future.get(2, TimeUnit.SECONDS);
            long elapsed = System.currentTimeMillis() - cancelStart;
            assertEquals(GitCommandRunner.ABORT_EXIT_CODE, result.exitCode(), result.output());
            assertTrue(elapsed <= 2000, "运行中取消耗时 " + elapsed + "ms");
        } finally {
            runtime.clear(taskId);
            executor.shutdownNow();
        }
    }

    /**
     * 按平台给出明确慢命令；非 Windows/类 Unix 平台由 Assumptions 跳过。
     */
    private String[] slowCommand() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = os.contains("win");
        assumeTrue(windows || os.contains("nux") || os.contains("nix")
                        || os.contains("mac") || os.contains("darwin"),
                "不支持的平台: " + os);
        return windows
                ? new String[]{"cmd", "/c", "ping -n 10 127.0.0.1 > NUL"}
                : new String[]{"sh", "-c", "sleep 10"};
    }

    /**
     * B1：MERGE 阶段取消标记即时生效，≤2s 终态 CANCELLED 且项目锁释放。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void cancelDuringMergeReachesCancelledWithinTwoSeconds() throws Exception {
        when(mergeService.merge(anyLong(), any(), anyList(), anyString(), any(), anyLong()))
                .thenAnswer(inv -> {
                    BooleanSupplier cancel = inv.getArgument(4);
                    long start = System.currentTimeMillis();
                    while (System.currentTimeMillis() - start < 5000) {
                        if (cancel != null && cancel.getAsBoolean()) {
                            break;
                        }
                        Thread.sleep(25);
                    }
                    return successOutcome();
                });

        Project project = newProject("cancel-merge-" + System.nanoTime());
        long taskId = createMergeTask(project);
        Thread.sleep(300);

        long cancelStart = System.currentTimeMillis();
        mockMvc.perform(post("/api/tasks/" + taskId + "/cancel").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        MvcResult done = awaitTerminal(taskId, "CANCELLED", 2000);
        long elapsed = System.currentTimeMillis() - cancelStart;

        assertTrue(elapsed <= 2000, "取消耗时 " + elapsed + "ms 超过 2s");
        assertEquals("CANCELLED", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.status"));
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    /**
     * B2：整体超时 5s、准备阶段阻塞 >5s → TIMEOUT 且 failed_stage 为当前阶段。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void overallTimeoutDuringPrepareWritesTimeoutAndFailedStage() throws Exception {
        when(workspaceService.prepare(any(), anyString(), any(), any(), anyLong()))
                .thenAnswer(inv -> {
                    long deadline = inv.getArgument(4);
                    BooleanSupplier cancel = inv.getArgument(3);
                    while (System.currentTimeMillis() < deadline + 1200) {
                        if (cancel != null && cancel.getAsBoolean()) {
                            break;
                        }
                        Thread.sleep(50);
                    }
                    return temp.resolve("ws");
                });

        long taskId = createTriggerTask(5, 60, 0);
        MvcResult done = awaitTerminal(taskId, "TIMEOUT", 10000);
        String failedStage = JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.failedStage");
        assertTrue(Set.of("MERGE", "PREPARE").contains(failedStage),
                "failed_stage=" + failedStage);
        assertNotNull(JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.errorMsg"));
        assertFalse(lockRepository.findById(taskRepository.findById(taskId)
                .orElseThrow().getProjectId()).isPresent());
    }

    /**
     * B3：取消与超时交叉——取消先于整体截止时间到达时 CANCELLED 优先。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void cancelBeforeDeadlineWinsOverTimeout() throws Exception {
        when(workspaceService.prepare(any(), anyString(), any(), any(), anyLong()))
                .thenAnswer(inv -> {
                    BooleanSupplier cancel = inv.getArgument(3);
                    long end = System.currentTimeMillis() + 3000;
                    while (System.currentTimeMillis() < end) {
                        if (cancel != null && cancel.getAsBoolean()) {
                            break;
                        }
                        Thread.sleep(50);
                    }
                    return temp.resolve("ws");
                });

        long taskId = createTriggerTask(5, 60, 0);
        Thread.sleep(300);
        mockMvc.perform(post("/api/tasks/" + taskId + "/cancel").with(csrf()))
                .andExpect(status().isOk());
        MvcResult done = awaitTerminal(taskId, "CANCELLED", 2000);
        assertEquals("CANCELLED", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.status"));
        assertNull(JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.failedStage"));
    }

    /**
     * A2：poll_interval=0 时轮询等待被钳制到最小 100ms，而不是 0。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void zeroPollIntervalClampsToMinimumHundredMillis() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicLong first = new AtomicLong();
        AtomicLong second = new AtomicLong();
        when(scriptExecutor.runOnce(any(), anyLong(), any(), anyString(), anyString(), anyString(),
                anyLong(), any()))
                .thenAnswer(inv -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) {
                        first.set(System.currentTimeMillis());
                    }
                    if (n == 2) {
                        second.set(System.currentTimeMillis());
                    }
                    return n == 1
                            ? new ScriptExecutor.AttemptResult(1, false, false, "retry")
                            : new ScriptExecutor.AttemptResult(0, false, false, "ok");
                });

        long taskId = createTriggerTaskDirect(60, 60, 0, "HTTP");
        awaitTerminal(taskId, "SUCCESS", 10000);
        assertEquals(2, calls.get());
        assertTrue(second.get() - first.get() >= 100,
                "轮询间隔 " + (second.get() - first.get()) + "ms 小于最小 100ms");
    }

    /**
     * A2：单步 deadline 由步骤超时累计而来，跨重试不重置，且受整体超时封顶。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void stepDeadlineIsAccumulatedAndNotResetPerAttempt() throws Exception {
        List<Long> deadlines = Collections.synchronizedList(new ArrayList<>());
        when(scriptExecutor.runOnce(any(), anyLong(), any(), anyString(), anyString(), anyString(),
                anyLong(), any()))
                .thenAnswer(inv -> {
                    deadlines.add(inv.getArgument(6));
                    return deadlines.size() == 1
                            ? new ScriptExecutor.AttemptResult(1, false, false, "retry")
                            : new ScriptExecutor.AttemptResult(0, false, false, "ok");
                });

        long before = System.currentTimeMillis();
        long taskId = createTriggerTaskDirect(60, 3, 0, "HTTP");
        awaitTerminal(taskId, "SUCCESS", 10000);
        assertEquals(2, deadlines.size(), deadlines.toString());
        assertEquals(deadlines.get(0), deadlines.get(1), "重试不应重置单步 deadline");
        assertTrue(deadlines.get(0) >= before + 2500 && deadlines.get(0) <= before + 6000,
                "单步 deadline=" + deadlines.get(0) + ", before=" + before);
    }

    /**
     * 已确认 bug：SCRIPT 步骤 Maven 退出码=1（BUILD FAILURE）曾按可重试轮询 166 次直到整体超时。
     *
     * <p>修复后 SCRIPT 任何非 0 退出码立即 FAILED：调用 1 次、attempts=1、步骤 FAILED、任务 FAILED。
     */
    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void scriptExitOneFailsImmediatelyWithoutRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        when(scriptExecutor.runOnce(any(), anyLong(), any(), anyString(), anyString(), anyString(),
                anyLong(), any()))
                .thenAnswer(inv -> {
                    calls.incrementAndGet();
                    return new ScriptExecutor.AttemptResult(1, false, false, "BUILD FAILURE");
                });

        long taskId = createTriggerTask(60, 60, 0);
        long start = System.currentTimeMillis();
        MvcResult done = awaitTerminal(taskId, "FAILED", 10000);
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(1, calls.get(), "SCRIPT exit 1 不应重试");
        assertTrue(elapsed < 3000, "SCRIPT exit 1 应立即失败，实际耗时 " + elapsed + "ms");
        assertEquals("FAILED", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.status"));
        TaskStep step = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).get(0);
        assertEquals("FAILED", step.getStatus());
        assertEquals(1, step.getAttempts());
        assertEquals(Integer.valueOf(1), step.getExitCode());
    }

    private MergeOutcome successOutcome() {
        return new MergeOutcome(MergeOutcome.Outcome.SUCCESS, "auto_merge/a1_x",
                List.of(), null, "baseSha", "autoSha", "merged");
    }

    private long createMergeTask(Project project) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return ((Number) JsonPath.read(created.getResponse().getContentAsString(),
                "$.data.id")).longValue();
    }

    private long createTriggerTask(int overallSeconds, int stepTimeoutSeconds, int pollSeconds)
            throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        Project project = newProject("runtime-" + suffix);
        Environment environment = newEnvironment("rt-env-" + suffix, "rt-key-" + suffix);
        TriggerConfig config = newConfig(project, environment, overallSeconds);
        newStep(config, 0, "echo ok", stepTimeoutSeconds, pollSeconds);
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + environment.getId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return ((Number) JsonPath.read(created.getResponse().getContentAsString(),
                "$.data.id")).longValue();
    }

    /**
     * 直接落库并调用编排器，绕过 Sprint1 仅允许 SCRIPT 的创建接口限制，
     * 用于验证 HTTP/JENKINS exitCode==1 轮询语义仍保留。
     */
    private long createTriggerTaskDirect(int overallSeconds, int stepTimeoutSeconds,
                                         int pollSeconds, String stepType) {
        String suffix = String.valueOf(System.nanoTime());
        Project project = newProject("runtime-http-" + suffix);
        Environment environment = newEnvironment("rt-http-env-" + suffix, "rt-http-key-" + suffix);
        TriggerConfig config = newConfig(project, environment, overallSeconds);
        newStep(config, 0, "echo ok", stepTimeoutSeconds, pollSeconds, stepType);
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setEnvironmentId(environment.getId());
        task.setBaseBranch(project.getBaseBranch());
        task.setSourceBranches("a1");
        task.setAutoBranch("auto_merge/a1_http_" + suffix);
        task.setStatus("PENDING");
        task.setStepTotal(1);
        task.setStepCurrent(0);
        task.setOverallTimeoutSeconds(overallSeconds);
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedByName("admin");
        task = taskRepository.saveAndFlush(task);
        orchestrator.runTriggerAsync(task.getId());
        return task.getId();
    }

    private MvcResult awaitTerminal(long taskId, String expected, int boundMillis) throws Exception {
        int polls = Math.max(1, boundMillis / 50);
        for (int i = 0; i < polls; i++) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId))
                    .andExpect(status().isOk())
                    .andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(),
                    "$.data.task.status");
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status) && !expected.equals(status)) {
                fail("unexpected terminal status=" + status + ", body="
                        + result.getResponse().getContentAsString());
            }
            Thread.sleep(50);
        }
        return fail("task " + taskId + " did not reach " + expected + " within " + boundMillis + "ms");
    }

    private Project newProject(String name) {
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl("file:///not/exist/" + name);
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private Environment newEnvironment(String name, String key) {
        Environment environment = new Environment();
        environment.setName(name);
        environment.setEnvKey(key);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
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

    private void newStep(TriggerConfig config, int index, String command, int timeout, int poll) {
        newStep(config, index, command, timeout, poll, "SCRIPT");
    }

    private void newStep(TriggerConfig config, int index, String command, int timeout, int poll,
                         String stepType) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setName("step" + index);
        step.setStepType(stepType);
        step.setConfigJson("{\"command\":\"" + command + "\",\"shell\":\"auto\"}");
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(timeout);
        step.setPollIntervalSeconds(poll);
        step.setEnabled(true);
        step.setDeleteBatchId(0L);
        step.setCreatedBy("admin");
        step.setUpdatedBy("admin");
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        stepRepository.saveAndFlush(step);
    }
}
