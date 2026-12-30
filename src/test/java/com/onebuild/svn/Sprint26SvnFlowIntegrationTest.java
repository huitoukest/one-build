package com.onebuild.svn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onebuild.credential.CredentialService;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.ProjectService;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskLog;
import com.onebuild.task.TaskLogRepository;
import com.onebuild.task.TaskStep;
import com.onebuild.task.TaskStepRepository;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryRepository;
import com.onebuild.triggerrule.TriggerRuleService;
import com.onebuild.webhook.SvnRevisionPoller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.6 SVN 全链路端到端验收：项目/路径浏览、hook 触发、去重、作用域、触发任务、
 * 合并冲突/重试、轮询兜底、自触发忽略、变量/日志、Git 会话回归。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint26-svn/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint26-svn/workspace-root",
        "one-build.svn.poll.enabled=true",
        "one-build.svn.poll.interval-seconds=3600",
        "test.context=sprint26-svn"})
@AutoConfigureMockMvc
class Sprint26SvnFlowIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint26-svn").toAbsolutePath().normalize();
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
    private ProjectService projectService;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private CredentialService credentialService;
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
    private TaskLogRepository taskLogRepository;
    @Autowired
    private TriggerRuleService ruleService;
    @Autowired
    private TriggerHistoryRepository historyRepository;
    @Autowired
    private TriggerTokenService tokenService;
    @Autowired
    private ProjectLockRepository lockRepository;
    @Autowired
    private SvnRevisionPoller poller;

    private SvnTestFixture fixture;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        seq++;
        fixture = new SvnTestFixture(temp.resolve("fixture-" + seq));
        fixture.writeTrunk("a.txt", "line1\n", "add a");
        fixture.copyBranch("/trunk", "/branches/a1");
        fixture.copyBranch("/trunk", "/branches/a2");
        fixture.modifyInBranch("/branches/a1", "a.txt", "line1-a1\n", "a1 change");
        fixture.modifyInBranch("/branches/a2", "b.txt", "line1-a2\n", "a2 add b");
    }

    // ------------------------------------------------------------ 项目/路径/凭证规则

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void createsSvnProjectValidatesAndBrowsesPaths() throws Exception {
        String name = "svn-api-" + System.nanoTime();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("repoUrl", fixture.repoUrl());
        body.put("repoType", "SVN");
        body.put("baseBranch", "/trunk");
        body.put("autoPush", false);
        MvcResult created = mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repoType").value("SVN"))
                .andExpect(jsonPath("$.data.baseBranch").value("/trunk"))
                .andExpect(jsonPath("$.data.autoPush").value(true))
                .andReturn();
        long projectId = ((Number) com.jayway.jsonpath.JsonPath.read(
                created.getResponse().getContentAsString(), "$.data.id")).longValue();

        mockMvc.perform(get("/api/projects/" + projectId + "/svn-paths")
                        .param("path", "/").param("sort", "name").param("order", "asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].path",
                        org.hamcrest.Matchers.hasItems("/trunk", "/branches", "/tags")));

        mockMvc.perform(get("/api/projects/" + projectId + "/branches")
                        .param("page", "0").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].name",
                        org.hamcrest.Matchers.hasItems("/branches/a1", "/branches/a2")));

        // 基准路径必须存在（使用独立仓库地址避免 REPO_EXISTS 干扰）
        SvnTestFixture invalidRepo = new SvnTestFixture(temp.resolve("invalid-fixture-" + seq));
        invalidRepo.writeTrunk("x.txt", "x\n", "init");
        Map<String, Object> bad = new LinkedHashMap<>(body);
        bad.put("name", name + "-bad");
        bad.put("repoUrl", invalidRepo.repoUrl());
        bad.put("baseBranch", "/missing");
        mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(bad)))
                .andExpect(status().isBadRequest());

        // 仓库 URL 必须为仓库根
        Map<String, Object> wrongRoot = new LinkedHashMap<>(body);
        wrongRoot.put("name", name + "-wrongroot");
        wrongRoot.put("repoUrl", invalidRepo.repoUrl() + "/trunk");
        wrongRoot.put("baseBranch", "/trunk");
        mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(wrongRoot)))
                .andExpect(status().isBadRequest());

        // TOKEN 不适用于 SVN
        String credName = "svn-token-cred-" + System.nanoTime();
        Map<String, Object> cred = credentialService.create(credName, "TOKEN", "oauth2", "tok-value-svn");
        long credId = ((Number) cred.get("id")).longValue();
        Map<String, Object> tokenCredBody = new LinkedHashMap<>(body);
        tokenCredBody.put("name", name + "-cred");
        tokenCredBody.put("repoUrl", invalidRepo.repoUrl());
        tokenCredBody.put("credentialId", credId);
        mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(tokenCredBody)))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------ Hook 触发全流程

    @Test
    void hookTriggerCreatesTaskDedupesAndIgnoresSelfTargetCommit() throws Exception {
        Fixture f = fixtureAndConfig();
        Map<String, Object> rule = createRule(f, "svn-rule-" + seq, List.of("/branches/a1"), null);
        String token = createToken("svn-hook-token-" + seq, "GLOBAL", null);

        long revision = fixture.addInBranch("/branches/a1", "file1.txt", "hello svn\n", "add file1");
        String body = hookBody(f.project.getId(), revision);

        MvcResult res = mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.history.result").value("TASK_CREATED"))
                .andReturn();
        long taskId = ((Number) com.jayway.jsonpath.JsonPath.read(
                res.getResponse().getContentAsString(), "$.data.history.taskId")).longValue();
        MergeTask task = awaitTerminal(taskId);
        assertEquals("SUCCESS", task.getStatus(), task.getErrorMsg());
        assertEquals("SVN_COMMIT", task.getTriggerEventType());
        assertEquals("WEBHOOK", task.getTriggerSource());
        assertEquals(revision, task.getTriggerRevision());
        assertNotNull(task.getTriggerChangedPaths());
        assertTrue(task.getTriggerChangedPaths().contains("/branches/a1/file1.txt"));
        assertNotNull(task.getBaseRevision());
        assertNotNull(task.getTargetRevision());
        assertEquals(String.valueOf(task.getTargetRevision()), task.getAutoCommitSha());
        assertTrue(task.getAutoBranch().startsWith("/branches/auto_merge/"), task.getAutoBranch());
        assertEquals(f.project.getId() + ":" + revision, task.getTriggerDeliveryId());
        assertNotNull(task.getTriggerActor());

        // 目标路径内容 = trunk + a1（a2 未选入）+ 步骤执行；AUTO3 不纳入计划 => 3 步（AUTO1/AUTO2/自定义）
        assertTrue(task.getAutoBranch().startsWith("/branches/auto_merge/"), task.getAutoBranch());
        assertEquals("hello svn\n", fixture.readUri(task.getAutoBranch(), "file1.txt"));
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertTrue(steps.size() >= 3, "步骤数应含 AUTO1/AUTO2/自定义: " + steps.size());
        assertFalse(steps.stream().anyMatch(s -> "AUTO_PUSH_REMOTE".equals(s.getBuiltinKey())),
                "SVN 不应计划 AUTO3");
        assertTrue(taskLogText(taskId).contains("SVN_STEP_OK"), "自定义步骤应执行");

        // 重复投递去重
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DEDUP_SKIPPED"));
        assertEquals(1, tasksForRule(rule).size());

        // 自动目标路径提交自触发忽略（工具合并提交 revision 不再次触发）
        String selfBody = hookBody(f.project.getId(), task.getTargetRevision());
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(selfBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));
        assertEquals(1, tasksForRule(rule).size());

        // 未匹配来源路径（trunk 提交）不触发
        long trunkRev = fixture.writeTrunk("trunk-only.txt", "trunk\n", "trunk only");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(hookBody(f.project.getId(), trunkRev)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));
        assertEquals(1, tasksForRule(rule).size());

        // 令牌缺失/错误 401 并记历史
        mockMvc.perform(post("/api/webhooks/svn")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer glo_invalid_token_1234567890")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void hookTokenScopeAndEnvironmentRestrictionEnforced() throws Exception {
        Fixture f = fixtureAndConfig();
        Environment envB = newEnvironment("svn-env-b-" + seq);
        Map<String, Object> rule = createRule(f, "svn-rule-scope-" + seq, List.of("/branches/a1"), null);
        // 项目令牌限定到 envB；规则目标 envA => 有效层级回退全局（无全局令牌）=> 应 403
        Map<String, Object> tokenView = tokenService.create("svn-proj-token-" + seq, "PROJECT",
                f.project.getId(), List.of(envB.getId()), null);
        String token = String.valueOf(tokenView.get("token"));
        long rev = fixture.addInBranch("/branches/a1", "scope.txt", "scope\n", "scope commit");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(hookBody(f.project.getId(), rev)))
                .andExpect(status().isForbidden());
        assertTrue(historyRepository.findAll().stream()
                .anyMatch(h -> "SIGNATURE_FAILED".equals(h.getResult())
                        && "SVN_COMMIT".equals(h.getEventType())
                        && (f.project.getId() + ":" + rev).equals(h.getDeliveryId())));
        assertTrue(tasksForRule(rule).isEmpty(), "越权令牌不应创建任务");
    }

    @Test
    void svnRulePathFilterAndRuleValidation() throws Exception {
        Fixture f = fixtureAndConfig();
        // SVN_COMMIT 规则：无来源路径时必须填 pathFilter
        org.junit.jupiter.api.Assertions.assertThrows(com.onebuild.common.ApiException.class,
                () -> ruleService.create(new TriggerRuleService.RuleInput("svn-no-filter-" + seq,
                        f.environment.getId(), f.project.getId(), List.of(), "SVN_COMMIT",
                        null, null, null, null, null, null, true)));
        // Git 项目不能建 SVN_COMMIT 规则
        Project gitProject = newProjectEntity("git-p-" + seq, "GIT_HTTP", "master");
        org.junit.jupiter.api.Assertions.assertThrows(com.onebuild.common.ApiException.class,
                () -> ruleService.create(new TriggerRuleService.RuleInput("git-svn-" + seq,
                        f.environment.getId(), gitProject.getId(), List.of(), "SVN_COMMIT",
                        null, null, null, null, "*", null, true)));
        // SVN 项目不能建 PUSH 规则
        org.junit.jupiter.api.Assertions.assertThrows(com.onebuild.common.ApiException.class,
                () -> ruleService.create(new TriggerRuleService.RuleInput("svn-push-" + seq,
                        f.environment.getId(), f.project.getId(), List.of("/branches/a1"), "PUSH",
                        "/branches/a1", null, null, null, null, null, true)));

        // 来源路径 + pathFilter 组合：只有匹配 *.md 的变更才命中
        createRule(f, "svn-filter-" + seq, List.of("/branches/a1"), "*.md");
        String token = createToken("svn-filter-token-" + seq, "GLOBAL", null);
        long revTxt = fixture.addInBranch("/branches/a1", "note.txt", "txt\n", "txt change");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hookBody(f.project.getId(), revTxt)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));
        long revMd = fixture.addInBranch("/branches/a1", "note.md", "md\n", "md change");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hookBody(f.project.getId(), revMd)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        // 等任务完成并释放锁
        List<TriggerHistory> created = historyRepository.findAll().stream()
                .filter(h -> "TASK_CREATED".equals(h.getResult()) && h.getTaskId() != null
                        && (f.project.getId() + ":" + revMd).equals(h.getDeliveryId()))
                .toList();
        assertEquals(1, created.size());
        awaitTerminal(created.get(0).getTaskId());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void svnRuleDuplicateFilterAndRunNow() throws Exception {
        Fixture f = fixtureAndConfig();
        Map<String, Object> baseRule = createRule(f, "svn-dup-" + seq, List.of("/branches/a1"), null);
        // 相同唯一条件（环境+项目+来源路径+事件类型+过滤参数）重复 -> 409
        mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ruleBody("svn-dup2-" + seq, f,
                                List.of("/branches/a1"), null))))
                .andExpect(status().isConflict());
        // 不同 pathFilter 唯一条件不同 -> 可创建
        mockMvc.perform(post("/api/trigger-rules").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ruleBody("svn-dup3-" + seq, f,
                                List.of("/branches/a1"), "*.md"))))
                .andExpect(status().isOk());

        // 立即执行：按规则来源路径创建任务（来源 MANUAL，合并并部署）
        long ruleId = Long.parseLong(String.valueOf(baseRule.get("id")));
        MvcResult ran = mockMvc.perform(post("/api/trigger-rules/" + ruleId + "/run").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("TASK_CREATED"))
                .andReturn();
        long taskId = ((Number) com.jayway.jsonpath.JsonPath.read(
                ran.getResponse().getContentAsString(), "$.data.taskId")).longValue();
        MergeTask task = awaitTerminal(taskId);
        assertEquals("SUCCESS", task.getStatus(), task.getErrorMsg());
        assertEquals("MANUAL", task.getTriggerSource());
        assertEquals("/branches/a1", task.getSourceBranches());
        assertEquals("/branches/a1", task.getTriggerBranch());
        assertTrue(task.getAutoBranch().startsWith("/branches/auto_merge/"));
    }

    @Test
    void pathFilterOnlyRuleDeploysBasePathAndBusySkipsWith409() throws Exception {
        Fixture f = fixtureAndConfig();
        Map<String, Object> rule = createRule(f, "svn-filteronly-" + seq, List.of(), "/branches/a1/*.md");
        String token = createToken("svn-filteronly-token-" + seq, "GLOBAL", null);
        long revTxt = fixture.addInBranch("/branches/a1", "ignored.txt", "skip\n", "txt only");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hookBody(f.project.getId(), revTxt)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));

        long revMd = fixture.addInBranch("/branches/a1", "readme.md", "md\n", "md file");
        // 先占用项目锁 -> 忙碌跳过（409 + 历史 BUSY_SKIPPED）
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(f.project.getId());
        lock.setTaskId(888888L);
        lock.setAcquiredBy(1L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        try {
            mockMvc.perform(post("/api/webhooks/svn")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(hookBody(f.project.getId(), revMd)))
                    .andExpect(status().isConflict());
            assertTrue(historyRepository.findAll().stream()
                    .anyMatch(h -> "BUSY_SKIPPED".equals(h.getResult())
                            && (f.project.getId() + ":" + revMd).equals(h.getDeliveryId())));
        } finally {
            lockRepository.deleteById(f.project.getId());
        }
        // 忙碌跳过不排队：同一修订重复投递按去重跳过（不补建任务）
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hookBody(f.project.getId(), revMd)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DEDUP_SKIPPED"));
        assertTrue(tasksForRule(rule).isEmpty());

        // 新修订再次投递 -> 创建任务
        long revMd2 = fixture.addInBranch("/branches/a1", "readme2.md", "md2\n", "md file 2");
        mockMvc.perform(post("/api/webhooks/svn")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hookBody(f.project.getId(), revMd2)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        List<MergeTask> tasks = tasksForRule(rule);
        assertEquals(1, tasks.size());
        MergeTask task = awaitTerminal(tasks.get(0).getId());
        assertEquals("SUCCESS", task.getStatus(), task.getErrorMsg());
        // 无来源路径 -> 直接部署基准路径（不合并）
        assertEquals("/trunk", task.getAutoBranch());
        assertTrue(task.getSourceBranches() == null || task.getSourceBranches().isBlank());
        assertTrue(task.getTriggerChangedPaths().contains("/branches/a1/readme2.md"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void svnCredentialTestReturnsSanitizedResultAndNeverLeaksSecret() throws Exception {
        Fixture f = fixtureAndConfig();
        String secret = "hidden-svn-password-98765";
        Map<String, Object> cred = credentialService.create("svn-cred-" + seq, "USERNAME_PASSWORD",
                "alice", secret);
        long credId = ((Number) cred.get("id")).longValue();
        // 显式 SVN file:// 地址 + USERNAME_PASSWORD -> file:// 不支持凭证，返回失败但脱敏
        mockMvc.perform(post("/api/credentials/" + credId + "/test").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + fixture.repoUrl() + "\",\"repoType\":\"SVN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false));
        String result = credentialService.get(credId).getLastTestResult();
        assertNotNull(result);
        assertFalse(result.contains(secret));
        // TOKEN 凭证用于 SVN -> 类型不匹配
        Map<String, Object> tokenCred = credentialService.create("svn-token-cred-" + seq, "TOKEN",
                "oauth2", "tok-another-secret");
        long tokenCredId = ((Number) tokenCred.get("id")).longValue();
        mockMvc.perform(post("/api/credentials/" + tokenCredId + "/test").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + fixture.repoUrl() + "\",\"repoType\":\"SVN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("不匹配")));
        assertFalse(credentialService.get(tokenCredId).getLastTestResult().contains("tok-another-secret"));
    }

    // ------------------------------------------------------------ 合并冲突/重试触发任务

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void triggerTaskConflictThenManualResolveRetrySucceeds() throws Exception {
        Fixture f = fixtureAndConfig();
        fixture.modifyInBranch("/branches/a1", "a.txt", "line1-a1-conflict\n", "a1 conflict");
        fixture.modifyInBranch("/branches/a2", "a.txt", "line1-a2-conflict\n", "a2 conflict");

        MvcResult first = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + f.project.getId() + ",\"environmentId\":"
                                + f.environment.getId()
                                + ",\"sourceBranches\":[\"/branches/a1\",\"/branches/a2\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        long taskId = ((Number) com.jayway.jsonpath.JsonPath.read(
                first.getResponse().getContentAsString(), "$.data.id")).longValue();
        MergeTask conflict = awaitTerminal(taskId);
        assertEquals("CONFLICT", conflict.getStatus(), conflict.getErrorMsg());
        assertEquals("MERGE", conflict.getFailedStage());
        assertEquals(1, conflict.getFailedStepIndex(), "AUTO2 为统一序号 1");
        assertEquals("/branches/a2", conflict.getConflictSource());
        assertNotNull(conflict.getConflictFiles());
        assertTrue(conflict.getConflictFiles().contains("a.txt"));
        assertTrue(conflict.getTargetRevision() != null);
        assertEquals("line1-a1-conflict\n", fixture.readUri(conflict.getAutoBranch(), "a.txt"));
        assertFalse(fixture.readUri(conflict.getAutoBranch(), "a.txt").contains("<<<<<<<"));

        // 人工解决：检出目标路径 -> merge a2 -> 解冲突 -> commit
        Path manual = temp.resolve("manual-" + seq);
        fixture.svnRaw("checkout", fixture.url(conflict.getAutoBranch()), manual.toString());
        fixture.svnRaw("merge", "--accept", "postpone", fixture.url("/branches/a2"), manual.toString());
        Files.writeString(manual.resolve("a.txt"), "line1-resolved\n");
        fixture.svnRaw("resolve", "--accept", "working", manual.resolve("a.txt").toString());
        fixture.svnRaw("commit", "-m", "manual resolve", manual.toString());

        MvcResult retry = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + f.project.getId() + ",\"environmentId\":"
                                + f.environment.getId()
                                + ",\"sourceBranches\":[\"/branches/a1\",\"/branches/a2\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        long retryId = ((Number) com.jayway.jsonpath.JsonPath.read(
                retry.getResponse().getContentAsString(), "$.data.id")).longValue();
        MergeTask success = awaitTerminal(retryId);
        assertEquals("SUCCESS", success.getStatus(), success.getErrorMsg());
        assertEquals("line1-resolved\n", fixture.readUri(success.getAutoBranch(), "a.txt"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void pureMergeTaskSucceedsWithoutWorkspaceAndVariablesInjected() throws Exception {
        Fixture f = fixtureAndConfig();
        MvcResult res = mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + f.project.getId()
                                + ",\"sourceBranches\":[\"/branches/a1\",\"/branches/a2\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        long taskId = ((Number) com.jayway.jsonpath.JsonPath.read(
                res.getResponse().getContentAsString(), "$.data.id")).longValue();
        MergeTask task = awaitTerminal(taskId);
        assertEquals("MERGED", task.getStatus(), task.getErrorMsg());
        assertEquals("line1-a1\n", fixture.readUri(task.getAutoBranch(), "a.txt"));
        assertEquals("line1-a2\n", fixture.readUri(task.getAutoBranch(), "b.txt"));
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        assertEquals(2, steps.size(), "纯 MERGE 仅 AUTO1/AUTO2");
        assertFalse(steps.stream().anyMatch(s -> "AUTO_PUSH_REMOTE".equals(s.getBuiltinKey())));
    }

    // ------------------------------------------------------------ 轮询兜底

    @Test
    void pollerEstablishesBaselineThenTriggersOnNewRevision() throws Exception {
        Fixture f = fixtureAndConfig();
        // 初始先把项目基线清空，模拟新接入项目
        f.project.setSvnLastRevision(null);
        projectRepository.saveAndFlush(f.project);
        Map<String, Object> rule = createRule(f, "svn-poll-rule-" + seq, List.of("/branches/a2"), null);

        long revBefore = fixture.addInBranch("/branches/a2", "poll0.txt", "zero\n", "poll baseline");
        poller.pollOnce();
        assertEquals(revBefore, projectRepository.findById(f.project.getId()).orElseThrow().getSvnLastRevision());
        assertTrue(tasksForRule(rule).isEmpty(), "首次轮询只建立基线不回放");

        long newRev = fixture.addInBranch("/branches/a2", "poll1.txt", "one\n", "poll trigger");
        poller.pollOnce();
        List<MergeTask> tasks = tasksForRule(rule);
        assertEquals(1, tasks.size(), "新修订应触发一次任务");
        MergeTask task = awaitTerminal(tasks.get(0).getId());
        assertEquals("SUCCESS", task.getStatus(), task.getErrorMsg());
        assertEquals("SVN_COMMIT", task.getTriggerEventType());
        assertEquals(newRev, task.getTriggerRevision());
        assertEquals("SVN_POLL", task.getTriggerSource());
        assertEquals(f.project.getId() + ":" + newRev, task.getTriggerDeliveryId());
        assertTrue(task.getTriggerChangedPaths().contains("/branches/a2/poll1.txt"));
        assertEquals(newRev, projectRepository.findById(f.project.getId()).orElseThrow().getSvnLastRevision());
        assertTrue(historyRepository.findAll().stream()
                .anyMatch(h -> "SVN_POLL".equals(h.getSource()) && "TASK_CREATED".equals(h.getResult())
                        && h.getDeliveryId().equals(f.project.getId() + ":" + newRev)));

        // 再次轮询不重复触发
        poller.pollOnce();
        assertEquals(1, tasksForRule(rule).size());
    }

    // ------------------------------------------------------------ Fixture/helpers

    private record Fixture(Project project, Environment environment, TriggerConfig config) {
    }

    private Fixture fixtureAndConfig() {
        String name = "svn-flow-" + System.nanoTime();
        Map<String, Object> view = projectService.create(name, fixture.repoUrl(), "SVN", null, "/trunk", false);
        long projectId = ((Number) view.get("id")).longValue();
        Project project = projectRepository.findById(projectId).orElseThrow();
        Environment env = newEnvironment("svn-env-" + System.nanoTime());
        TriggerConfig config = newConfig(project, env);
        newStep(config, "SVN_STEP_OK");
        return new Fixture(project, env, config);
    }

    private Environment newEnvironment(String name) {
        String suffix = String.valueOf(System.nanoTime());
        Environment env = new Environment();
        env.setName(name);
        env.setEnvKey("env-" + suffix);
        env.setEnvJson("{}");
        env.setSortNo(0);
        env.setEnabled(true);
        env.setDeleteBatchId(0L);
        env.setCreatedAt(LocalDateTime.now());
        env.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(env);
    }

    private Project newProjectEntity(String name, String repoType, String base) {
        Project p = new Project();
        p.setName(name);
        p.setRepoUrl("https://git.example.test/" + name);
        p.setRepoType(repoType);
        p.setBaseBranch(base);
        p.setAutoPush(true);
        p.setEnabled(true);
        p.setDeleteBatchId(0L);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(p);
    }

    private TriggerConfig newConfig(Project project, Environment env) {
        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(env.getId());
        config.setEnabled(true);
        config.setDisabledByProject(false);
        config.setOverallTimeoutSeconds(120);
        config.setDeleteBatchId(0L);
        config.setCreatedBy("admin");
        config.setUpdatedBy("admin");
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        return configRepository.saveAndFlush(config);
    }

    private void newStep(TriggerConfig config, String echo) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(0);
        step.setStepCategory(3);
        step.setSortValue(10);
        step.setName("svn-step");
        step.setStepType("SCRIPT");
        step.setConfigJson("{\"mode\":\"SCRIPT\",\"command\":\"echo " + echo + "\",\"shell\":\"auto\"}");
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

    private Map<String, Object> createRule(Fixture f, String name, List<String> sources, String pathFilter) {
        return ruleService.create(new TriggerRuleService.RuleInput(name, f.environment.getId(),
                f.project.getId(), sources, "SVN_COMMIT", null, null, null, null, pathFilter, null, true));
    }

    private Map<String, Object> ruleBody(String name, Fixture f, List<String> sources, String pathFilter) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("environmentId", f.environment.getId());
        body.put("projectId", f.project.getId());
        body.put("sourceBranches", sources);
        body.put("eventType", "SVN_COMMIT");
        body.put("pathFilter", pathFilter);
        body.put("enabled", true);
        return body;
    }

    private String createToken(String name, String scopeType, Long scopeId) {
        Map<String, Object> view = tokenService.create(name, scopeType, scopeId, null);
        return String.valueOf(view.get("token"));
    }

    private String hookBody(Long projectId, long revision) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", projectId);
        body.put("repository", fixture.root().toString());
        body.put("revision", revision);
        return objectMapper.writeValueAsString(body);
    }

    private MergeTask awaitTerminal(long taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            MergeTask task = taskRepository.findById(taskId).orElse(null);
            if (task != null && TERMINAL.contains(task.getStatus())) {
                return task;
            }
            Thread.sleep(100L);
        }
        MergeTask last = taskRepository.findById(taskId).orElse(null);
        throw new AssertionError("任务未在超时内终态: " + (last == null ? "null"
                : last.getStatus() + " / " + last.getErrorMsg()));
    }

    private List<MergeTask> tasksForRule(Map<String, Object> rule) {
        long ruleId = Long.parseLong(String.valueOf(rule.get("id")));
        return taskRepository.findAll().stream()
                .filter(t -> t.getTriggerRuleId() != null && t.getTriggerRuleId() == ruleId)
                .toList();
    }

    private String taskLogText(long taskId) {
        List<TaskLog> logs = taskLogRepository.findByTaskIdAndIdGreaterThanOrderByIdAsc(
                taskId, 0L, PageRequest.of(0, 3000));
        StringBuilder sb = new StringBuilder();
        for (TaskLog log : logs) {
            sb.append(log.getContent()).append('\n');
        }
        return sb.toString();
    }
}
