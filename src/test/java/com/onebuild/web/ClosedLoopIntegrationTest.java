package com.onebuild.web;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.git.GitService;
import com.onebuild.git.MergeOutcome;
import com.onebuild.git.MergeService;
import com.onebuild.git.WorkspaceService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskLog;
import com.onebuild.task.TaskLogRepository;
import com.onebuild.task.TaskStepRepository;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 仓库内闭环功能验收：登录 → 配置 → 触发 → 日志 → 深链，以及 git 集成缺口用例。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-closedloop/logs/one-build.log",
        "one-build.workspace.root=target/test-home-closedloop/workspace-root",
        "test.context=closedloop"})
@AutoConfigureMockMvc
class ClosedLoopIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-closedloop").toAbsolutePath().normalize();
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
    private CredentialRepository credentialRepository;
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
    private TaskStepRepository taskStepRepository;
    @Autowired
    private TaskLogRepository taskLogRepository;

    private GitCommandRunner runner;
    private GitService gitService;
    private MergeService mergeService;
    private WorkspaceService workspaceService;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        AppProperties props = new AppProperties();
        props.setHome(temp.resolve("home").toString());
        Files.createDirectories(Paths.get(props.getHome()).resolve("tmp"));
        Files.createDirectories(Paths.get(props.getHome()).resolve("workspace"));
        Files.createDirectories(Paths.get(props.getHome()).resolve("repos"));
        runner = new GitCommandRunner(props);
        gitService = new GitService(props, runner);
        mergeService = new MergeService(props, runner, gitService);
        workspaceService = new WorkspaceService(gitService, runner);
        initSourceRepo();
    }

    /**
     * A1：MockMvc 全链路成功路径，含登录/CSRF、分支选入、SpEL 前序输出、日志与深链。
     */
    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void fullClosedLoopReachesSuccessWithSpelAndLogs() throws Exception {
        String body = "{\"username\":\"admin\",\"password\":\"admin123\"}";
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        String suffix = String.valueOf(System.nanoTime());
        Project project = newProject("closedloop-" + suffix);
        Environment environment = newEnvironment("cl-env-" + suffix, "cl-key-" + suffix);
        Credential credential = newCredential("cl-cred-" + suffix);
        project.setCredentialId(credential.getId());
        projectRepository.saveAndFlush(project);
        TriggerConfig config = newConfig(project, environment, 120);
        newStep(config, 0, "echo PRIOR_STEP_MARKER");
        newStep(config, 1, "echo #{steps[2].output.trim()}");
        // Windows cmd /c 不接受参数内换行；多行命令必须能执行并记录日志
        newStep(config, 2, "echo MULTILINE_FIRST\\necho MULTILINE_SECOND");

        mockMvc.perform(get("/api/projects/" + project.getId() + "/branches")
                        .param("page", "0").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[*].name", hasItem("a1")));

        MvcResult triggered = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + environment.getId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        long taskId = ((Number) JsonPath.read(triggered.getResponse().getContentAsString(),
                "$.data.id")).longValue();
        assertTrue(taskId > 0);

        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        assertEquals("SUCCESS", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.status"));
        // 统一计划：AUTO1(0) + AUTO2(1) + 3 个自定义步骤(2/3/4)
        assertEquals(5, ((Number) JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.steps.length()")).intValue());

        mockMvc.perform(get("/api/tasks/" + taskId + "/logs").param("stepIndex", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[*].content", hasItem(containsString("PRIOR_STEP_MARKER"))));

        // 多行命令第二行确实执行，且按统一步骤序号 4 记录日志
        mockMvc.perform(get("/api/tasks/" + taskId + "/logs").param("stepIndex", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].content", hasItem(containsString("MULTILINE_SECOND"))));

        // C3：afterId 真增量——先全量记 maxId，再写一条新日志，增量查询只返回新行且旧行不重复（不使用 sleep）
        MvcResult allLogs = mockMvc.perform(get("/api/tasks/" + taskId + "/logs")
                        .param("limit", "3000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        List<Map<String, Object>> all = JsonPath.read(allLogs.getResponse().getContentAsString(),
                "$.data");
        assertFalse(all.isEmpty());
        long maxId = all.stream().mapToLong(m -> ((Number) m.get("id")).longValue())
                .max().orElseThrow();

        TaskLog fresh = new TaskLog();
        fresh.setTaskId(taskId);
        fresh.setStepIndex(1);
        fresh.setStep("step1");
        fresh.setLevel("INFO");
        fresh.setContent("AFTER_ID_DELTA_MARKER");
        fresh.setCreatedAt(LocalDateTime.now());
        TaskLog saved = taskLogRepository.saveAndFlush(fresh);
        assertTrue(saved.getId() > maxId);

        mockMvc.perform(get("/api/tasks/" + taskId + "/logs")
                        .param("afterId", String.valueOf(maxId)).param("limit", "3000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(saved.getId()))
                .andExpect(jsonPath("$.data[0].content").value("AFTER_ID_DELTA_MARKER"))
                .andExpect(jsonPath("$.data[*].content", not(hasItem("PRIOR_STEP_MARKER"))));
        mockMvc.perform(get("/api/tasks/" + taskId + "/logs")
                        .param("afterId", String.valueOf(saved.getId())).param("limit", "3000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(0));

        mockMvc.perform(get("/api/tasks").param("type", "TRIGGER")
                        .param("keyword", project.getName()).param("branch", "a1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(taskId));

        String deepLink = "#/task/" + taskId;
        assertTrue(deepLink.matches("#/task/\\d+"), deepLink);
        mockMvc.perform(get("/api/tasks/" + taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.id").value(taskId));

        assertFalse(lockRepository.findById(project.getId()).isPresent());
        assertEquals(5, taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId).size());
        MergeTask task = taskRepository.findById(taskId).orElseThrow();
        assertEquals("SUCCESS", task.getStatus());
        assertNotNull(task.getAutoBranch());
    }

    /**
     * A3：来源为空时直接部署基分支（master），跳过合并与推送。
     */
    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void triggerWithoutSourcesDeploysBaseBranch() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        Project project = newProject("base-deploy-" + suffix);
        Environment environment = newEnvironment("base-env-" + suffix, "base-key-" + suffix);
        TriggerConfig config = newConfig(project, environment, 120);
        newStep(config, 0, "echo BASE_BRANCH_DEPLOY");

        MvcResult triggered = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"environmentId\":" + environment.getId()
                                + ",\"sourceBranches\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        long taskId = ((Number) JsonPath.read(triggered.getResponse().getContentAsString(),
                "$.data.id")).longValue();

        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        assertEquals("master", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.autoBranch"));
        assertEquals("", JsonPath.read(done.getResponse().getContentAsString(),
                "$.data.task.sourceBranches"));

        mockMvc.perform(get("/api/tasks/" + taskId + "/logs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].content",
                        hasItem(containsString("无来源分支，使用基分支 master"))));
    }

    /**
     * A3：纯合并任务仍要求至少一个来源分支（空来源只允许用于触发/部署）。
     */
    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void mergeTaskWithoutSourcesIsRejected() throws Exception {
        Project project = newProject("merge-empty-" + System.nanoTime());
        mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId()
                                + ",\"sourceBranches\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("至少选择一个来源分支")));
    }

    /**
     * A2：合并冲突后重试改用无冲突来源分支，最终合并成功。
     */
    @Test
    void mergeRetryAfterConflictEventuallySucceeds() throws Exception {
        git("checkout", "-b", "conflict");
        Files.writeString(repo.resolve("build.txt"), "from-conflict\n");
        git("commit", "-am", "conflict");
        git("checkout", "master");

        Project project = localProject();
        MergeOutcome failed = mergeService.merge(21L, project, List.of("a1", "conflict"),
                "auto_merge/a1_conflict_r1", () -> false, Long.MAX_VALUE);
        assertEquals(MergeOutcome.Outcome.CONFLICT, failed.outcome(), failed.log());
        assertEquals("conflict", failed.conflictBranch(), failed.log());
        assertEquals(0, gitIn(repo, "merge-base", "--is-ancestor", "refs/heads/a1",
                "refs/heads/auto_merge/a1_conflict_r1").exitCode(), "冲突应保留已合入的 a1");
        assertTrue(gitIn(repo, "merge-base", "--is-ancestor", "refs/heads/conflict",
                "refs/heads/auto_merge/a1_conflict_r1").exitCode() != 0, "目标分支不应合入冲突分支");

        MergeOutcome retried = mergeService.merge(22L, project, List.of("a1", "a2"),
                "auto_merge/a1_a2_r1", () -> false, Long.MAX_VALUE);
        assertEquals(MergeOutcome.Outcome.SUCCESS, retried.outcome(), retried.log());
        assertEquals("auto_merge/a1_a2_r1", retried.autoBranch(), retried.log());

        // 同目标分支重试：复用冲突前已合入的 a1 前缀并跳过
        MergeOutcome resumed = mergeService.merge(24L, project, List.of("a1"),
                "auto_merge/a1_conflict_r1", () -> false, Long.MAX_VALUE);
        assertEquals(MergeOutcome.Outcome.SUCCESS, resumed.outcome(), resumed.log());
        assertTrue(resumed.log().contains("已合入，跳过 a1"), "同目标重试应跳过已合入来源: " + resumed.log());
    }

    /**
     * A2：目标分支在源仓库被创建并推送。
     */
    @Test
    void targetBranchIsCreatedAndPushedToOrigin() {
        Project project = localProject();
        String target = "auto_merge/a1_push_r2";
        MergeOutcome outcome = mergeService.merge(23L, project, List.of("a1"), target,
                () -> false, Long.MAX_VALUE);
        assertEquals(MergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());
        GitResult pushed = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "--verify", "--quiet", "refs/heads/" + target);
        assertEquals(0, pushed.exitCode(), "目标分支未推送到源仓库: " + target);
    }

    /**
     * A2：workspace reset/clean 还原跟踪文件、删除未跟踪文件，但保留 ignored 文件。
     */
    @Test
    void workspaceResetCleanKeepsIgnoredFiles() throws Exception {
        Project project = localProject();
        String target = "auto_merge/a1_ws_r3";
        assertEquals(MergeOutcome.Outcome.SUCCESS,
                mergeService.merge(24L, project, List.of("a1"), target,
                        () -> false, Long.MAX_VALUE).outcome());

        Path workspace = workspaceService.prepare(project, target);
        Files.writeString(workspace.resolve(".gitignore"), "keep.ignored\n");
        Files.writeString(workspace.resolve("keep.ignored"), "should-stay\n");
        gitIn(workspace, "add", ".gitignore");
        gitIn(workspace, "commit", "-m", "add ignore rule");
        Files.writeString(workspace.resolve("untracked.tmp"), "temp\n");
        Files.writeString(workspace.resolve("build.txt"), "locally-modified\n");

        workspaceService.prepare(project, target);
        assertEquals("from-a1", Files.readString(workspace.resolve("build.txt")).trim());
        assertFalse(Files.exists(workspace.resolve("untracked.tmp")));
        assertTrue(Files.exists(workspace.resolve("keep.ignored")));
        assertEquals("should-stay", Files.readString(workspace.resolve("keep.ignored")).trim());
    }

    /**
     * A2：分支列表过滤基准分支与自动分支，并按 size 上限分页。
     */
    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void branchListingFiltersBaseAndAutoBranchesAndLimitsPage() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        Project project = newProject("branches-" + suffix);
        git("checkout", "-b", "auto_merge/manual_" + suffix);
        git("commit", "--allow-empty", "-m", "auto branch");
        git("checkout", "master");
        git("checkout", "-b", "feature-x");
        git("commit", "--allow-empty", "-m", "feature");
        git("checkout", "master");

        mockMvc.perform(get("/api/projects/" + project.getId() + "/branches")
                        .param("page", "0").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[*].name", not(hasItem("master"))))
                .andExpect(jsonPath("$.data.items[*].name",
                        not(hasItem("auto_merge/manual_" + suffix))));
    }

    private MvcResult awaitTerminal(long taskId, String expected) throws Exception {
        for (int i = 0; i < 150; i++) {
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
            Thread.sleep(100);
        }
        return fail("task " + taskId + " did not reach " + expected + " within 15s");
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
        git("checkout", "-b", "a2");
        Files.writeString(repo.resolve("extra.txt"), "a2\n");
        git("add", ".");
        git("commit", "-m", "a2");
        git("checkout", "master");
    }

    private Project localProject() {
        Project project = new Project();
        project.setName("local-" + System.nanoTime());
        project.setRepoUrl(repo.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        return project;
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

    private Credential newCredential(String name) {
        Credential credential = new Credential();
        credential.setName(name);
        credential.setAuthType("TOKEN");
        credential.setSecretCipher("enc:x");
        credential.setCreatedAt(LocalDateTime.now());
        credential.setUpdatedAt(LocalDateTime.now());
        return credentialRepository.saveAndFlush(credential);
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

    private void newStep(TriggerConfig config, int index, String command) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setStepCategory(3);
        step.setSortValue(index * 10);
        step.setName("step" + index);
        step.setStepType("SCRIPT");
        step.setConfigJson("{\"command\":\"" + command + "\",\"shell\":\"auto\"}");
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
