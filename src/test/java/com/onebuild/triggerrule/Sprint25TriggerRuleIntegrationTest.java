package com.onebuild.triggerrule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.hasSize;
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

/**
 * Sprint 2.5 统一触发规则集成验收：必选收口/唯一条件防重/过滤参数/CRUD/启停/Cron 预览/立即执行/历史。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint25-rule/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint25-rule/workspace-root",
        "test.context=sprint25-rule"})
@AutoConfigureMockMvc
class Sprint25TriggerRuleIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint25-rule").toAbsolutePath().normalize();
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
    private TriggerRuleRepository ruleRepository;
    @Autowired
    private TriggerHistoryRepository historyRepository;
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private ProjectLockRepository lockRepository;

    @BeforeEach
    void reset() {
        historyRepository.deleteAll();
        ruleRepository.deleteAll();
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void ruleValidationNormalizationAndUniqueness() throws Exception {
        Project project = newProject("rule-val");
        Environment env = newEnvironment("rule-val-env");

        Map<String, Object> created = postRule(ruleBody("push-rule", env.getId(), project.getId(),
                List.of("feature/b", "feature/a", "feature/a", " "), "PUSH")
                .with("branchFilter", "feature/*"), 200);
        String ruleId = String.valueOf(created.get("id"));
        assertTrue(ruleId.matches("\\d{17,19}"), "rule id 应为雪花字符串: " + ruleId);
        assertTrue(Long.parseLong(ruleId) > 9_007_199_254_740_992L);
        assertEquals("PUSH", created.get("eventType"));
        assertEquals(List.of("feature/a", "feature/b"), created.get("sourceBranches"));
        assertEquals("feature/a, feature/b", created.get("sourceBranchesText"));
        assertEquals("branch=feature/*", created.get("filterText"));
        assertEquals("feature/*", created.get("branchFilter"));
        assertEquals(env.getId().intValue(), ((Number) created.get("environmentId")).intValue());
        assertEquals(project.getId().intValue(), ((Number) created.get("projectId")).intValue());
        assertEquals(Boolean.TRUE, created.get("enabled"));
        assertNull(created.get("lastTrigger"));

        // 唯一条件（环境+项目+归一化来源集合+事件类型+过滤参数）重复 → 409
        mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("push-rule-dup", env.getId(), project.getId(),
                                List.of("feature/a", "feature/b"), "PUSH").with("branchFilter", "feature/*"))))
                .andExpect(status().isConflict());

        // 过滤参数不同则条件不同
        Map<String, Object> differentFilter = postRule(ruleBody("push-rule-2", env.getId(), project.getId(),
                List.of("feature/a", "feature/b"), "PUSH").with("branchFilter", "release/*"), 200);
        assertNotNull(differentFilter.get("id"));

        // 必选收口校验
        expectRuleBadRequest(ruleBody("no-env", null, project.getId(), List.of(), "PUSH")
                .with("branchFilter", "*"));
        expectRuleBadRequest(ruleBody("no-project-no-source", env.getId(), null, List.of(), "PUSH")
                .with("branchFilter", "*"));
        expectRuleBadRequest(ruleBody("base-branch-source", env.getId(), project.getId(),
                List.of("master"), "PUSH").with("branchFilter", "*"));
        Map<String, Object> pushSourceOnlyFilter = postRule(ruleBody("push-no-filter", env.getId(),
                project.getId(), List.of("feature/a"), "PUSH"), 200);
        assertNull(pushSourceOnlyFilter.get("branchFilter"));
        assertEquals("按来源分支匹配", pushSourceOnlyFilter.get("filterText"));
        mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("push-no-filter-dup", env.getId(), project.getId(),
                                List.of("feature/a"), "PUSH"))))
                .andExpect(status().isConflict());
        expectRuleBadRequest(ruleBody("push-no-source-no-filter", env.getId(), project.getId(),
                List.of(), "PUSH"));
        expectRuleBadRequest(ruleBody("tag-no-filter", env.getId(), project.getId(),
                List.of("feature/a"), "TAG"));
        expectRuleBadRequest(ruleBody("mr-no-filter", env.getId(), project.getId(),
                List.of("feature/a"), "MR_MERGED"));
        expectRuleBadRequest(ruleBody("cron-no-project", env.getId(), null, List.of("feature/a"), "CRON")
                .with("cronExpression", "0 0 2 * * *"));
        expectRuleBadRequest(ruleBody("cron-bad", env.getId(), project.getId(), List.of(), "CRON")
                .with("cronExpression", "not-cron"));
        expectRuleBadRequest(ruleBody("unknown-env", 99999999L, project.getId(), List.of("feature/a"), "PUSH")
                .with("branchFilter", "*"));
        expectRuleBadRequest(ruleBody("unknown-project", env.getId(), 99999999L, List.of("feature/a"), "PUSH")
                .with("branchFilter", "*"));
        expectRuleBadRequest(ruleBody("unknown-event", env.getId(), project.getId(), List.of("feature/a"), "BOGUS"));
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooMany.add("feature/b" + i);
        }
        expectRuleBadRequest(ruleBody("too-many", env.getId(), project.getId(), tooMany, "PUSH")
                .with("branchFilter", "*"));

        // 仅来源分支（无项目）允许；不同事件类型与过滤参数
        Map<String, Object> sourceOnly = postRule(ruleBody("source-only", env.getId(), null,
                List.of("feature/a"), "TAG").with("tagFilter", "v*"), 200);
        assertNull(sourceOnly.get("projectId"));
        assertEquals("tag=v*", sourceOnly.get("filterText"));
        Map<String, Object> mrSource = postRule(ruleBody("mr-source", env.getId(), project.getId(),
                List.of(), "MR_MERGED").with("mrSourceFilter", "feature/*"), 200);
        assertEquals("source=feature/*", mrSource.get("filterText"));
        Map<String, Object> mrTarget = postRule(ruleBody("mr-target", env.getId(), project.getId(),
                List.of(), "MR_MERGED").with("mrTargetFilter", "master"), 200);
        assertEquals("target=master", mrTarget.get("filterText"));
        Map<String, Object> cron = postRule(ruleBody("cron-ok", env.getId(), project.getId(),
                List.of(), "CRON").with("cronExpression", "0 0 2 * * *"), 200);
        assertEquals("0 0 2 * * *", cron.get("filterText"));

        // 更新：条件与其他规则冲突 409；更新自身同条件成功；事件类型切换清空其他过滤字段
        String sourceOnlyId = String.valueOf(sourceOnly.get("id"));
        mockMvc.perform(put("/api/trigger-rules/" + sourceOnlyId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("source-only-dup", env.getId(), null,
                                List.of("feature/a"), "TAG").with("tagFilter", "v*"))))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/trigger-rules/" + sourceOnlyId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("switch-to-push", env.getId(), null,
                                List.of("feature/a"), "PUSH").with("branchFilter", "feature/*")
                                .with("tagFilter", "v*"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventType").value("PUSH"))
                .andExpect(jsonPath("$.data.tagFilter").value((Object) null))
                .andExpect(jsonPath("$.data.filterText").value("branch=feature/*"));
        mockMvc.perform(put("/api/trigger-rules/" + ruleId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("push-rule-renamed", env.getId(), project.getId(),
                                List.of("feature/a", "feature/b"), "PUSH").with("branchFilter", "feature/*"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("push-rule-renamed"));
        mockMvc.perform(put("/api/trigger-rules/" + ruleId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(ruleBody("conflict-update", env.getId(), project.getId(),
                                List.of("feature/a", "feature/b"), "PUSH").with("branchFilter", "release/*"))))
                .andExpect(status().isConflict());

        // 启停与列表筛选（ID 均为字符串）
        mockMvc.perform(put("/api/trigger-rules/" + ruleId + "/enabled").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        mockMvc.perform(get("/api/trigger-rules")
                        .param("environmentId", String.valueOf(env.getId()))
                        .param("projectId", String.valueOf(project.getId()))
                        .param("eventType", "PUSH")
                        .param("enabled", "false")
                        .param("keyword", "renamed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(ruleId))
                .andExpect(jsonPath("$.data.items[0].enabled").value(false));
        mockMvc.perform(get("/api/trigger-rules").param("eventType", "CRON"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(String.valueOf(cron.get("id"))));

        // 删除
        mockMvc.perform(delete("/api/trigger-rules/" + ruleId).with(csrf()))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/trigger-rules/" + ruleId).with(csrf()))
                .andExpect(status().isNotFound());
        assertFalse(ruleRepository.findById(Long.parseLong(ruleId)).isPresent());
        mockMvc.perform(get("/api/trigger-rules").param("keyword", "renamed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void cronPreviewRunNowHistoryAndBusy() throws Exception {
        // Cron 预览：合法返回下次 3 次执行时间，非法 400
        mockMvc.perform(post("/api/trigger-rules/cron-preview").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expression\":\"0 0 9 * * 1-5\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.expression").value("0 0 9 * * 1-5"))
                .andExpect(jsonPath("$.data.timezone").isNotEmpty())
                .andExpect(jsonPath("$.data.next", hasSize(3)));
        MvcResult preview = mockMvc.perform(post("/api/trigger-rules/cron-preview").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expression\":\"0 */5 * * * *\"}"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> previewData = data(preview);
        @SuppressWarnings("unchecked")
        List<String> next = (List<String>) previewData.get("next");
        assertNotNull(next);
        assertEquals(3, next.size());
        for (String time : next) {
            assertTrue(time.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), "预览时间格式: " + time);
        }
        mockMvc.perform(post("/api/trigger-rules/cron-preview").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expression\":\"not a cron\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-rules/cron-preview").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expression\":\"\"}"))
                .andExpect(status().isBadRequest());

        // 准备可执行的项目+环境+配置
        Fixture fixture = configuredFixture("rule-run");
        Map<String, Object> rule = postRule(ruleBody("run-rule", fixture.environment().getId(),
                fixture.project().getId(), List.of("feature/a"), "PUSH").with("branchFilter", "feature/*"), 200);
        String ruleId = String.valueOf(rule.get("id"));

        // 立即执行：source=MANUAL，生成 TASK_CREATED 历史与任务
        MvcResult run = mockMvc.perform(post("/api/trigger-rules/" + ruleId + "/run").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.source").value("MANUAL"))
                .andExpect(jsonPath("$.data.ruleId").value(ruleId))
                .andExpect(jsonPath("$.data.eventType").value("PUSH"))
                .andExpect(jsonPath("$.data.taskId").isNumber())
                .andReturn();
        Map<String, Object> runData = data(run);
        assertTrue(String.valueOf(runData.get("id")).matches("\\d{17,19}"), "history id 应为雪花字符串");
        long taskId = ((Number) runData.get("taskId")).longValue();
        MergeTask task = taskRepository.findById(taskId).orElseThrow();
        assertEquals("TRIGGER", task.getTaskType());
        assertEquals("MANUAL", task.getTriggerSource());
        assertEquals(Long.parseLong(ruleId), task.getTriggerRuleId());
        assertEquals("run-rule", task.getTriggerRuleName());
        assertEquals("PUSH", task.getTriggerEventType());
        assertEquals("feature/a", task.getSourceBranches());
        assertEquals("admin", task.getTriggerActor());

        // 历史查询 + lastTrigger 回填
        mockMvc.perform(get("/api/trigger-histories").param("ruleId", ruleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(String.valueOf(runData.get("id"))))
                .andExpect(jsonPath("$.data.items[0].ruleId").value(ruleId))
                .andExpect(jsonPath("$.data.items[0].result").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.items[0].taskId").value(taskId));
        mockMvc.perform(get("/api/trigger-histories").param("ruleId", ruleId).param("result", "BUSY_SKIPPED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
        mockMvc.perform(get("/api/trigger-histories").param("ruleId", ruleId).param("keyword", "run-rule"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));
        mockMvc.perform(get("/api/trigger-histories").param("ruleId", "abc"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/trigger-rules").param("keyword", "run-rule"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].lastTrigger.result").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.items[0].lastTrigger.taskId").value(taskId));

        // 项目忙碌 → 记录 BUSY_SKIPPED 并不创建新任务
        Fixture busyFixture = configuredFixture("rule-busy");
        Map<String, Object> busyRule = postRule(ruleBody("busy-rule", busyFixture.environment().getId(),
                busyFixture.project().getId(), List.of("feature/b"), "PUSH").with("branchFilter", "feature/*"), 200);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(busyFixture.project().getId());
        lock.setTaskId(999999L);
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        try {
            long before = taskRepository.count();
            mockMvc.perform(post("/api/trigger-rules/" + busyRule.get("id") + "/run").with(csrf()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.result").value("BUSY_SKIPPED"))
                    .andExpect(jsonPath("$.data.taskId").value((Object) null));
            assertEquals(before, taskRepository.count(), "忙碌跳过不创建新任务");
            mockMvc.perform(get("/api/trigger-histories").param("ruleId", String.valueOf(busyRule.get("id"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(1))
                    .andExpect(jsonPath("$.data.items[0].result").value("BUSY_SKIPPED"))
                    .andExpect(jsonPath("$.data.items[0].errorMsg").isNotEmpty());
        } finally {
            lockRepository.deleteById(busyFixture.project().getId());
        }

        // 未绑定项目规则不可立即执行
        Map<String, Object> noProject = postRule(ruleBody("no-project-rule", fixture.environment().getId(),
                null, List.of("feature/c"), "PUSH").with("branchFilter", "feature/*"), 200);
        mockMvc.perform(post("/api/trigger-rules/" + noProject.get("id") + "/run").with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void triggerRuleEndpointsRequireAdminAndCsrf() throws Exception {
        mockMvc.perform(get("/api/trigger-rules"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/trigger-histories"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "user", roles = "USER")
    void normalUserCannotAccessTriggerRulesOrHistory() throws Exception {
        mockMvc.perform(get("/api/trigger-rules")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-rules/cron-preview")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expression\":\"0 * * * * *\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-histories")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void adminWriteWithoutCsrfRejected() throws Exception {
        mockMvc.perform(post("/api/trigger-rules")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    private Map<String, Object> postRule(Map<String, Object> body, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json(body)))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        if (expectedStatus == 200) {
            Map<String, Object> envelope = envelope(result);
            assertEquals(0, ((Number) envelope.get("code")).intValue());
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) envelope.get("data");
            return payload;
        }
        return Map.of();
    }

    private void expectRuleBadRequest(Map<String, Object> body) throws Exception {
        mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json(body)))
                .andExpect(status().isBadRequest());
    }

    private RuleBody ruleBody(String name, Long environmentId, Long projectId, List<String> sources,
                              String eventType) {
        return new RuleBody(name, environmentId, projectId, sources, eventType);
    }

    /** 触发规则创建/更新请求体（含可空过滤字段）。 */
    private static final class RuleBody extends LinkedHashMap<String, Object> {
        RuleBody(String name, Long environmentId, Long projectId, List<String> sources, String eventType) {
            put("name", name);
            put("environmentId", environmentId);
            put("projectId", projectId);
            put("sourceBranches", sources);
            put("eventType", eventType);
            put("branchFilter", null);
            put("tagFilter", null);
            put("mrSourceFilter", null);
            put("mrTargetFilter", null);
            put("cronExpression", null);
            put("enabled", true);
        }

        RuleBody with(String key, Object value) {
            put(key, value);
            return this;
        }
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    private Map<String, Object> envelope(MvcResult result) throws Exception {
        return objectMapper.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
    }

    private Map<String, Object> data(MvcResult result) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) envelope(result).get("data");
        return payload;
    }

    private record Fixture(Project project, Environment environment) {
    }

    private Fixture configuredFixture(String prefix) {
        Project project = newProject(prefix);
        Environment environment = newEnvironment(prefix + "-env");
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(environment.getId());
        config.setEnabled(true);
        config.setDisabledByProject(false);
        config.setOverallTimeoutSeconds(60);
        config.setDeleteBatchId(0L);
        config.setCreatedBy("admin");
        config.setUpdatedBy("admin");
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.saveAndFlush(config);
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(0);
        step.setStepCategory(3);
        step.setSortValue(10);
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
        return new Fixture(project, environment);
    }

    private Project newProject(String prefix) {
        String suffix = String.valueOf(System.nanoTime());
        Project project = new Project();
        project.setName(prefix + "-" + suffix);
        project.setRepoUrl("file:///not/exist/" + prefix + "-" + suffix);
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private Environment newEnvironment(String name) {
        String suffix = String.valueOf(System.nanoTime());
        Environment environment = new Environment();
        environment.setName(name + "-" + suffix);
        environment.setEnvKey("env-" + suffix);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }
}
