package com.onebuild.environment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.ProjectLockService;
import com.onebuild.task.TaskService;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sprint 2.8 追加需求：环境仅管理员可见/可部署（adminOnly）的后端权限与隔离验收。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint28-adminonly/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint28-adminonly/workspace-root",
        "test.context=sprint28-adminonly"})
@AutoConfigureMockMvc
class Sprint28AdminOnlyEnvironmentIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint28-adminonly").toAbsolutePath().normalize();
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
    private ProjectLockRepository lockRepository;
    @Autowired
    private ProjectLockService projectLockService;
    @Autowired
    private TaskService taskService;

    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        repo = makeRepo("repo-" + System.nanoTime());
    }

    /** a) adminOnly CRUD、SUPER_ADMIN 全量、ADMIN 归属隔离与 adminOnly 设置权限。 */
    @Test
    void adminOnlyEnvironmentCrudAndOwnershipVisibility() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        long adminAId = createUser(superSession, "adm-a-" + suffix, "AdmAPass123", "ADMIN");
        long adminBId = createUser(superSession, "adm-b-" + suffix, "AdmBPass123", "ADMIN");
        createUser(superSession, "usr-a-" + suffix, "UsrAPass123", "USER");
        MockHttpSession sessionA = login("adm-a-" + suffix, "AdmAPass123", "ROLE_ADMIN");
        MockHttpSession sessionB = login("adm-b-" + suffix, "AdmBPass123", "ROLE_ADMIN");
        MockHttpSession userSession = login("usr-a-" + suffix, "UsrAPass123", "ROLE_USER");

        long prodSuper = createEnv(superSession, "prod-super-" + suffix, "prods" + suffix, true);
        long devSuper = createEnv(superSession, "dev-super-" + suffix, "devs" + suffix, false);
        assertEquals(true, environmentRepository.findById(prodSuper).orElseThrow().getAdminOnly());
        assertEquals(false, environmentRepository.findById(devSuper).orElseThrow().getAdminOnly());

        // PUT 切换与缺省保留
        putJson(superSession, "/api/environments/" + prodSuper,
                envBody("prod-super-" + suffix, "prods" + suffix, false));
        assertEquals(false, environmentRepository.findById(prodSuper).orElseThrow().getAdminOnly());
        putJson(superSession, "/api/environments/" + prodSuper,
                envBody("prod-super-" + suffix, "prods" + suffix, true));
        assertEquals(true, environmentRepository.findById(prodSuper).orElseThrow().getAdminOnly());
        putJson(superSession, "/api/environments/" + devSuper,
                "{\"name\":\"dev-super-" + suffix + "\",\"envKey\":\"devs" + suffix + "\"}");
        assertEquals(false, environmentRepository.findById(devSuper).orElseThrow().getAdminOnly());

        long prodA = createEnv(sessionA, "prod-a-" + suffix, "proda" + suffix, true);
        long devA = createEnv(sessionA, "dev-a-" + suffix, "deva" + suffix, false);
        long devB = createEnv(sessionB, "dev-b-" + suffix, "devb" + suffix, false);
        assertEquals(adminAId, environmentRepository.findById(prodA).orElseThrow().getOwnerId());
        assertEquals(adminBId, environmentRepository.findById(devB).orElseThrow().getOwnerId());

        String superNames = listEnvNames(superSession);
        assertTrue(superNames.contains("prod-super-" + suffix));
        assertTrue(superNames.contains("prod-a-" + suffix));
        String adminANames = listEnvNames(sessionA);
        assertTrue(adminANames.contains("prod-a-" + suffix), "普通管理员可见本人归属 adminOnly 环境");
        assertTrue(adminANames.contains("dev-a-" + suffix));
        assertFalse(adminANames.contains("prod-super-" + suffix));
        assertFalse(adminANames.contains("dev-b-" + suffix));

        // 普通管理员不可修改/删除超管或他人环境；仅可修改自己环境的 adminOnly
        mockMvc.perform(put("/api/environments/" + prodSuper).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envBody("prod-super-" + suffix, "prods" + suffix, false)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/environments/" + prodSuper).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/environments/" + devB).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envBody("dev-b-" + suffix, "devb" + suffix, true)))
                .andExpect(status().isForbidden());
        putJson(sessionA, "/api/environments/" + prodA,
                envBody("prod-a-" + suffix, "proda" + suffix, false));
        assertEquals(false, environmentRepository.findById(prodA).orElseThrow().getAdminOnly());
        putJson(sessionA, "/api/environments/" + prodA,
                envBody("prod-a-" + suffix, "proda" + suffix, true));
        assertEquals(true, environmentRepository.findById(prodA).orElseThrow().getAdminOnly());

        // 超管可管理任意环境的 adminOnly
        putJson(superSession, "/api/environments/" + prodA,
                envBody("prod-a-" + suffix, "proda" + suffix, false));
        assertEquals(false, environmentRepository.findById(prodA).orElseThrow().getAdminOnly());

        // USER 不允许进入环境管理接口
        mockMvc.perform(get("/api/environments").session(userSession))
                .andExpect(status().isForbidden());
    }

    /** b) USER 不可见/不可部署 adminOnly 环境，任务列表/详情/日志/取消与部署上下文全部隔离。 */
    @Test
    void userCannotSeeOrDeployAdminOnlyEnvironmentsAndTasks() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        createUser(superSession, "alice-" + suffix, "AlicePass123", "USER");
        MockHttpSession userSession = login("alice-" + suffix, "AlicePass123", "ROLE_USER");

        Project project = createProject(superSession, "proj-" + suffix, repo.toString());
        String devName = "dev-" + suffix;
        String prodName = "prod-" + suffix;
        long devId = createEnv(superSession, devName, "dev" + suffix, false);
        long prodId = createEnv(superSession, prodName, "prod" + suffix, true);
        addConfigAndStep(project.getId(), devId);
        addConfigAndStep(project.getId(), prodId);

        // 当前指针指向隐藏环境 prod
        putJson(superSession, "/api/projects/" + project.getId() + "/current-environment",
                "{\"environmentId\":" + prodId + "}");

        LocalDateTime older = LocalDateTime.now().minusMinutes(5);
        LocalDateTime newer = LocalDateTime.now();
        MergeTask prodTask = insertTask(project.getId(), prodId, "SUCCESS", "alice-" + suffix,
                "prod-branch", older);
        MergeTask prodSecretUserTask = insertTask(project.getId(), prodId, "SUCCESS",
                "secret-prod-user", "prod-secret", older.minusSeconds(1));
        MergeTask devTask = insertTask(project.getId(), devId, "SUCCESS", "bob-dev",
                "dev-branch", newer);

        String deployBody = getJson(userSession, "/api/projects/" + project.getId() + "/deploy-environments");
        assertEquals(1, ((Number) JsonPath.read(deployBody, "$.data.length()")).intValue());
        assertEquals(devName, JsonPath.read(deployBody, "$.data[0].name"));
        assertEquals(false, JsonPath.read(deployBody, "$.data[0].adminOnly"));
        assertFalse(deployBody.contains(prodName), "USER 部署环境列表不得泄露 adminOnly 环境名");

        String contextBody = getJson(userSession, "/api/projects/" + project.getId() + "/deployment-context");
        Object effective = JsonPath.read(contextBody, "$.data.currentEnvironmentId");
        assertTrue(effective == null || Long.valueOf(devId).equals(((Number) effective).longValue()),
                "当前指针指向隐藏环境时应回退可见环境或 null: " + contextBody);
        assertFalse(contextBody.contains(prodName), "部署上下文不得泄露 adminOnly 环境名");

        // 显式指定 prod 的读/写接口 403
        mockMvc.perform(get("/api/projects/" + project.getId() + "/selection")
                        .param("environmentId", String.valueOf(prodId)).session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/last-success")
                        .param("environmentId", String.valueOf(prodId)).session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/operators")
                        .param("environmentId", String.valueOf(prodId)).session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + project.getId() + "/current-environment").with(csrf())
                        .session(userSession).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + prodId + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection").with(csrf())
                        .session(userSession).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + prodId + ",\"sourceBranches\":[\"dev-branch\"]}"))
                .andExpect(status().isForbidden());

        long taskCountBefore = taskRepository.count();
        mockMvc.perform(post("/api/trigger-tasks").with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":" + prodId
                                + ",\"sourceBranches\":[]}"))
                .andExpect(status().isForbidden());
        assertEquals(taskCountBefore, taskRepository.count(), "USER 触发 adminOnly 环境不得建任务");

        // USER 触发公共环境正常（等待执行完成，释放 @TempDir git 仓库句柄）
        MvcResult devTrigger = mockMvc.perform(post("/api/trigger-tasks").with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":" + devId
                                + ",\"sourceBranches\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.environmentId").value(devId))
                .andReturn();
        awaitTerminal(superSession, idOf(devTrigger), "SUCCESS");

        String listBody = getJson(userSession, "/api/tasks?projectId=" + project.getId());
        assertFalse(listBody.contains("\"id\":" + prodTask.getId()), "USER 任务列表不得含 adminOnly 环境任务");
        assertFalse(listBody.contains(prodName));
        assertTrue(listBody.contains("\"id\":" + devTask.getId()));
        String prodFilterBody = getJson(userSession,
                "/api/tasks?projectId=" + project.getId() + "&environmentId=" + prodId);
        assertEquals(0, ((Number) JsonPath.read(prodFilterBody, "$.data.total")).intValue());

        mockMvc.perform(get("/api/tasks/" + prodTask.getId()).session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + prodTask.getId() + "/logs").session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/" + prodTask.getId() + "/cancel").with(csrf())
                        .session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + devTask.getId()).session(userSession))
                .andExpect(status().isOk());

        String lastSelectionBody = getJson(userSession, "/api/projects/" + project.getId() + "/last-selection");
        assertFalse(lastSelectionBody.contains("prod-branch"), "最近选入不得来自隐藏环境任务");
        assertFalse(lastSelectionBody.contains(prodName));
        String operatorsBody = getJson(userSession, "/api/projects/" + project.getId() + "/operators");
        assertTrue(operatorsBody.contains("bob-dev"));
        assertFalse(operatorsBody.contains("secret-prod-user"), "操作人不得泄露隐藏环境任务发起人");
    }

    /** P1 回归：availability/project.view 不得向 USER 泄露 adminOnly 环境的排队/运行任务明细。 */
    @Test
    void availabilityAndProjectViewHideAdminOnlyQueueAndRunningTasks() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        createUser(superSession, "alice-avail-" + suffix, "AliceAvail123", "USER");
        MockHttpSession userSession = login("alice-avail-" + suffix, "AliceAvail123", "ROLE_USER");

        Project project = createProject(superSession, "avail-proj-" + suffix, repo.toString());
        String devName = "avail-dev-" + suffix;
        String prodName = "avail-prod-" + suffix;
        long devId = createEnv(superSession, devName, "adev" + suffix, false);
        long prodId = createEnv(superSession, prodName, "aprod" + suffix, true);
        addConfigAndStep(project.getId(), devId);
        addConfigAndStep(project.getId(), prodId);
        String availUrl = "/api/projects/" + project.getId() + "/availability";
        String projectUrl = "/api/projects/" + project.getId();

        // 场景 1：公共环境 dev 运行中持锁 + adminOnly prod 排队中
        MergeTask devRunning = insertLockedRunningTask(project.getId(), devId, "dev-worker");
        MergeTask prodQueued = insertTask(project.getId(), prodId, "QUEUED", "prod-worker", "",
                LocalDateTime.now());

        String userAvail = getJson(userSession, availUrl);
        assertTrue(userAvail.contains("\"busy\":true"));
        assertEquals(0, ((Number) JsonPath.read(userAvail, "$.data.queuedCount")).intValue());
        assertEquals(0, ((Number) JsonPath.read(userAvail, "$.data.queued.length()")).intValue());
        assertEquals(devRunning.getId(), ((Number) JsonPath.read(userAvail, "$.data.taskId")).longValue());
        assertEquals("dev-worker", JsonPath.read(userAvail, "$.data.operator"));
        assertFalse(userAvail.contains("prod-worker"));
        assertFalse(userAvail.contains(prodName));
        assertEquals(0, ((Number) JsonPath.read(
                getJson(userSession, projectUrl), "$.data.queuedCount")).intValue());

        String superAvail = getJson(superSession, availUrl);
        assertEquals(1, ((Number) JsonPath.read(superAvail, "$.data.queuedCount")).intValue());
        assertEquals(prodQueued.getId(),
                ((Number) JsonPath.read(superAvail, "$.data.queued[0].taskId")).longValue());
        assertTrue(superAvail.contains(prodName));
        assertEquals(1, ((Number) JsonPath.read(
                getJson(superSession, projectUrl), "$.data.queuedCount")).intValue());

        // 场景 2：仅 adminOnly prod 运行中持锁 + prod 排队中 → USER 不得看到 prod 任何明细
        devRunning.setStatus("SUCCESS");
        taskRepository.saveAndFlush(devRunning);
        projectLockService.release(project.getId(), devRunning.getId());
        MergeTask prodRunning = insertLockedRunningTask(project.getId(), prodId, "secret-prod-worker");

        String userAvail2 = getJson(userSession, availUrl);
        assertEquals(0, ((Number) JsonPath.read(userAvail2, "$.data.queuedCount")).intValue());
        assertEquals(0, ((Number) JsonPath.read(userAvail2, "$.data.queued.length()")).intValue());
        assertFalse(userAvail2.contains("\"taskId\""), "不可见锁任务不得输出 taskId 明细");
        assertFalse(userAvail2.contains("\"operator\""), "不可见锁任务不得输出 operator 明细");
        assertFalse(userAvail2.contains(prodName));
        assertFalse(userAvail2.contains("QUEUED"));
        assertFalse(userAvail2.contains("EXECUTING"));
        assertFalse(userAvail2.contains("secret-prod-worker"));
        assertFalse(userAvail2.contains("prod-worker"));
        assertEquals(0, ((Number) JsonPath.read(
                getJson(userSession, projectUrl), "$.data.queuedCount")).intValue());

        String superAvail2 = getJson(superSession, availUrl);
        assertEquals(prodRunning.getId(), ((Number) JsonPath.read(superAvail2, "$.data.taskId")).longValue());
        assertEquals(1, ((Number) JsonPath.read(superAvail2, "$.data.queuedCount")).intValue());
    }

    private MergeTask insertLockedRunningTask(Long projectId, Long environmentId, String actor) {
        MergeTask task = insertTask(projectId, environmentId, "EXECUTING", actor, "",
                LocalDateTime.now());
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(projectId);
        lock.setTaskId(task.getId());
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        return task;
    }

    /** c) 超管/归属普通管理员/自动化系统上下文允许使用 adminOnly 环境；EnvironmentAccess 判定。 */
    @Test
    void adminsAndAutomationCanUseAdminOnlyEnvironments() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        createUser(superSession, "adm-c-" + suffix, "AdmCPass123", "ADMIN");
        createUser(superSession, "usr-c-" + suffix, "UsrCPass123", "USER");
        MockHttpSession adminSession = login("adm-c-" + suffix, "AdmCPass123", "ROLE_ADMIN");
        MockHttpSession userSession = login("usr-c-" + suffix, "UsrCPass123", "ROLE_USER");

        Project superProject = createProject(superSession, "sproj-" + suffix, repo.toString());
        String prodName = "prod-super-" + suffix;
        long superProd = createEnv(superSession, prodName, "psup" + suffix, true);
        addConfigAndStep(superProject.getId(), superProd);

        String superDeploy = getJson(superSession,
                "/api/projects/" + superProject.getId() + "/deploy-environments");
        assertTrue(superDeploy.contains(prodName));
        assertTrue(superDeploy.contains("\"adminOnly\":true"));
        MvcResult superTrigger = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .session(superSession).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + superProject.getId() + ",\"environmentId\":"
                                + superProd + ",\"sourceBranches\":[]}"))
                .andExpect(status().isOk()).andReturn();
        awaitTerminal(superSession, idOf(superTrigger), "SUCCESS");

        // 普通管理员在自己归属的项目/环境上可部署
        Path adminRepo = makeRepo("admin-repo-" + System.nanoTime());
        Project adminProject = createProject(adminSession, "aproj-" + suffix, adminRepo.toString());
        long adminProd = createEnv(adminSession, "prod-adm-" + suffix, "padm" + suffix, true);
        addConfigAndStep(adminProject.getId(), adminProd);
        String adminDeploy = getJson(adminSession,
                "/api/projects/" + adminProject.getId() + "/deploy-environments");
        assertTrue(adminDeploy.contains("prod-adm-" + suffix));
        assertTrue(adminDeploy.contains("\"adminOnly\":true"));
        MvcResult adminTrigger = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .session(adminSession).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + adminProject.getId() + ",\"environmentId\":"
                                + adminProd + ",\"sourceBranches\":[]}"))
                .andExpect(status().isOk()).andReturn();
        awaitTerminal(superSession, idOf(adminTrigger), "SUCCESS");

        // 未登录/system 自动化上下文仍可部署 adminOnly 环境
        SecurityContextHolder.clearContext();
        try {
            Map<String, Object> created = taskService.createTriggerTask(
                    adminProject.getId(), adminProd, List.of());
            assertNotNull(created.get("id"));
            awaitTerminal(superSession, ((Number) created.get("id")).longValue(), "SUCCESS");
        } finally {
            SecurityContextHolder.clearContext();
        }

        Environment prodEntity = environmentRepository.findById(adminProd).orElseThrow();
        assertEquals(true, EnvironmentAccess.canSee(prodEntity), "未认证系统上下文可见 adminOnly");
        setAuth("usr-c-" + suffix, "ROLE_USER");
        assertFalse(EnvironmentAccess.canSee(prodEntity), "普通用户不可见 adminOnly");
        setAuth("adm-c-" + suffix, "ROLE_ADMIN");
        assertTrue(EnvironmentAccess.canSee(prodEntity), "管理员可见 adminOnly");
        setAuth("admin", "ROLE_SUPER_ADMIN");
        assertTrue(EnvironmentAccess.canSee(prodEntity), "超管可见 adminOnly");
        SecurityContextHolder.clearContext();

        // 复核 USER 侧全程看不到隐藏环境名
        assertFalse(getJson(userSession, "/api/projects/" + superProject.getId() + "/deploy-environments")
                .contains(prodName));
    }

    // ------------------------------------------------------------------ helpers

    private void setAuth(String username, String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority(role))));
    }

    private MvcResult awaitTerminal(MockHttpSession session, long taskId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId).session(session))
                    .andExpect(status().isOk()).andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(), "$.data.task.status");
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("task " + taskId + " reached " + status + ": "
                        + result.getResponse().getContentAsString());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("task " + taskId + " did not reach " + expected);
    }

    private MergeTask insertTask(Long projectId, Long environmentId, String status,
                                 String actor, String sourceBranches, LocalDateTime finishedAt) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(projectId);
        task.setEnvironmentId(environmentId);
        task.setBaseBranch("master");
        task.setAutoBranch("master");
        task.setSourceBranches(sourceBranches);
        task.setStatus(status);
        task.setCreatedByName(actor);
        task.setCreatedAt(finishedAt.minusMinutes(1));
        task.setFinishedAt(finishedAt);
        return taskRepository.saveAndFlush(task);
    }

    private void addConfigAndStep(Long projectId, Long environmentId) {
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(projectId);
        config.setEnvironmentId(environmentId);
        config.setEnabled(true);
        config.setDisabledByProject(false);
        config.setOverallTimeoutSeconds(120);
        config.setDeleteBatchId(0L);
        config.setCreatedBy("admin");
        config.setUpdatedBy("admin");
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.saveAndFlush(config);

        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(2);
        step.setStepCategory(3);
        step.setSortValue(25);
        step.setName("step0");
        step.setStepType("SCRIPT");
        step.setConfigJson("{\"command\":\"echo ok\",\"shell\":\"auto\"}");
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

    private Project createProject(MockHttpSession session, String name, String repoUrl) throws Exception {
        MvcResult result = postJson(session, "/api/projects",
                "{\"name\":\"" + name + "\",\"repoUrl\":\"" + escape(repoUrl)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"}");
        return projectRepository.findById(idOf(result)).orElseThrow();
    }

    private long createEnv(MockHttpSession session, String name, String key, boolean adminOnly)
            throws Exception {
        return idOf(postJson(session, "/api/environments", envBody(name, key, adminOnly)));
    }

    private static String envBody(String name, String key, Boolean adminOnly) {
        return "{\"name\":\"" + name + "\",\"envKey\":\"" + key + "\""
                + (adminOnly == null ? "" : ",\"adminOnly\":" + adminOnly) + "}";
    }

    private String listEnvNames(MockHttpSession session) throws Exception {
        return getJson(session, "/api/environments");
    }

    private String getJson(MockHttpSession session, String url) throws Exception {
        return mockMvc.perform(get(url).session(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private MvcResult postJson(MockHttpSession session, String url, String body) throws Exception {
        return mockMvc.perform(post(url).with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
    }

    private MvcResult putJson(MockHttpSession session, String url, String body) throws Exception {
        return mockMvc.perform(put(url).with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
    }

    private long createUser(MockHttpSession superSession, String username, String password, String role)
            throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password
                + "\",\"role\":\"" + role + "\"}";
        return idOf(postJson(superSession, "/api/users", body));
    }

    private MockHttpSession login(String username, String password, String expectedRole) throws Exception {
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/api/auth/login").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.roles[0]").value(expectedRole));
        return session;
    }

    private static long idOf(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id")).longValue();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\");
    }

    private Path makeRepo(String name) throws Exception {
        Path dir = temp.resolve(name);
        Files.createDirectories(dir);
        git(dir, "init", "-b", "master", ".");
        git(dir, "config", "user.email", "it@local");
        git(dir, "config", "user.name", "it");
        Files.writeString(dir.resolve("build.txt"), "base " + name + "\n");
        git(dir, "add", ".");
        git(dir, "commit", "-m", "base");
        return dir;
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + output);
        }
    }
}
