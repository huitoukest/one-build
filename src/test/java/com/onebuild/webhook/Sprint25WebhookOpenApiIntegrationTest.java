package com.onebuild.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.token.TriggerTokenRepository;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryRepository;
import com.onebuild.triggerrule.TriggerRuleService;
import com.onebuild.triggerrule.WebhookDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.5 Webhook（GitHub/GitLab/Gitee/Gitea/generic）与开放触发 API 端到端验收。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint25-webhook/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint25-webhook/workspace-root",
        "test.context=sprint25-webhook"})
@AutoConfigureMockMvc
class Sprint25WebhookOpenApiIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint25-webhook").toAbsolutePath().normalize();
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
    private TriggerRuleService ruleService;
    @Autowired
    private TriggerHistoryRepository historyRepository;
    @Autowired
    private TriggerTokenService tokenService;
    @Autowired
    private TriggerTokenRepository tokenRepository;
    @Autowired
    private WebhookDeliveryRepository deliveryRepository;
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private ProjectLockRepository lockRepository;

    @BeforeEach
    void resetTokensAndDeliveries() {
        deliveryRepository.deleteAll();
        tokenRepository.deleteAll();
    }

    // ------------------------------------------------------------------ GitHub

    @Test
    void githubSignaturePriorityTagMrAndAutoMergeIgnored() throws Exception {
        Fixture fixture = fixture("gh");
        Map<String, Object> pushRule = createRule(fixture, "gh-push", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        Map<String, Object> tagRule = createRule(fixture, "gh-tag", List.of(), "TAG",
                null, "v*", null, null, null);
        Map<String, Object> mrRule = createRule(fixture, "gh-mr", List.of(), "MR_MERGED",
                null, null, "feature/*", "master", null);

        CreatedToken global = createToken("gh-global", "GLOBAL", null);
        CreatedToken envToken = createToken("gh-env", "ENVIRONMENT", fixture.environment.getId());

        // 环境级令牌存在时，全局令牌签名验签失败 401 且记 SIGNATURE_FAILED，不建任务
        String pushBody = githubPushBody(fixture.project, "feature/login", "a1b2c3d4e5", "alice");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(pushBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-global-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(global.raw, pushBody)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"))
                .andExpect(jsonPath("$.data.errorMsg").isNotEmpty());
        assertTrue(tasksForRule(pushRule).isEmpty(), "验签失败不得创建任务");

        // GitHub 不支持自定义 Authorization：仅带 Authorization 无签名 → 401
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(pushBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-auth-" + System.nanoTime())
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));

        // 有效环境级签名 → 202 创建 TRIGGER 任务，写历史与任务触发来源
        String delivery = "gh-push-" + System.nanoTime();
        MvcResult created = mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(pushBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", delivery)
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, pushBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.history.source").value("WEBHOOK"))
                .andExpect(jsonPath("$.data.history.eventType").value("PUSH"))
                .andExpect(jsonPath("$.data.history.result").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.history.ruleId").value(String.valueOf(pushRule.get("id"))))
                .andExpect(jsonPath("$.data.history.taskId").isNumber())
                .andReturn();
        long taskId = ((Number) JsonPath.read(created.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.history.taskId")).longValue();
        MergeTask task = taskRepository.findById(taskId).orElseThrow();
        assertEquals("TRIGGER", task.getTaskType());
        assertEquals("WEBHOOK", task.getTriggerSource());
        assertEquals(Long.parseLong(String.valueOf(pushRule.get("id"))), task.getTriggerRuleId());
        assertEquals("gh-push", task.getTriggerRuleName());
        assertEquals("PUSH", task.getTriggerEventType());
        assertEquals("feature/login", task.getTriggerBranch());
        assertEquals("a1b2c3d4e5", task.getTriggerCommitSha());
        assertEquals("alice", task.getTriggerActor());
        assertEquals(delivery, task.getTriggerDeliveryId());
        assertEquals("feature/login", task.getSourceBranches(), "规则来源集合为空时使用事件分支");
        lockRepository.deleteById(fixture.project.getId());

        // 重复 deliveryId：去重跳过 202 DEDUP_SKIPPED，不新建任务
        long tasksBeforeDup = tasksForRule(pushRule).size();
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(pushBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", delivery)
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, pushBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DEDUP_SKIPPED"))
                .andExpect(jsonPath("$.data.history.result").value("DEDUP_SKIPPED"));
        assertEquals(tasksBeforeDup, tasksForRule(pushRule).size(), "重复投递不得创建新任务");

        // 自动分支推送忽略
        String autoBody = githubPushBody(fixture.project, "auto_merge/loop_123", "auto1", "bot");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(autoBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-auto-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, autoBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("IGNORED"));
        assertEquals(tasksBeforeDup, tasksForRule(pushRule).size(), "auto_merge/ 分支推送不得触发");

        // 未匹配过滤条件 → 202 UNMATCHED 并记历史
        String unmatchedBody = githubPushBody(fixture.project, "other/branch", "u1", "alice");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(unmatchedBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-unmatched-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, unmatchedBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"))
                .andExpect(jsonPath("$.data.history.result").value("UNMATCHED"));
        assertTrue(tasksForRule(pushRule).size() == tasksBeforeDup);

        // Tag push 事件
        String tagBody = githubTagBody(fixture.project, "v1.2.3", "tagsha", "tagger");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(tagBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-tag-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, tagBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.history.eventType").value("TAG"));
        List<MergeTask> tagTasks = tasksForRule(tagRule);
        assertEquals(1, tagTasks.size());
        assertEquals("v1.2.3", tagTasks.get(0).getTriggerTag());
        assertEquals("tagsha", tagTasks.get(0).getTriggerCommitSha());
        lockRepository.deleteById(fixture.project.getId());

        // PR merged 事件（closed + merged=true）
        String mrBody = githubMrBody(fixture.project, 7, "feature/login", "master", "mergesha", "bob");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(mrBody)
                        .header("X-GitHub-Event", "pull_request")
                        .header("X-GitHub-Delivery", "gh-mr-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, mrBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.history.eventType").value("MR_MERGED"));
        List<MergeTask> mrTasks = tasksForRule(mrRule);
        assertEquals(1, mrTasks.size());
        assertEquals("7", mrTasks.get(0).getTriggerMrId());
        assertEquals("feature/login", mrTasks.get(0).getTriggerBranch());
        assertEquals("mergesha", mrTasks.get(0).getTriggerCommitSha());
    }

    @Test
    void earlyExitBranchesRequireValidSignature() throws Exception {
        Fixture fixture = fixture("gh-early");
        createRule(fixture, "gh-early-push", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        CreatedToken envToken = createToken("gh-early-env", "ENVIRONMENT", fixture.environment.getId());

        String autoBody = githubPushBody(fixture.project, "auto_merge/loop_123", "auto1", "bot");
        String autoDelivery = "gh-early-auto-" + System.nanoTime();
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(autoBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", autoDelivery))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));
        assertTrue(historyRepository.findAll().stream()
                .noneMatch(h -> autoDelivery.equals(h.getDeliveryId())
                        && ("IGNORED".equals(h.getResult()) || "UNMATCHED".equals(h.getResult()))));

        String unmatchedBody = githubPushBody(fixture.project, "other/branch", "u1", "alice");
        String unmatchedDelivery = "gh-early-miss-" + System.nanoTime();
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(unmatchedBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", unmatchedDelivery)
                        .header("X-Hub-Signature-256", "sha256=wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));
        assertTrue(historyRepository.findAll().stream()
                .noneMatch(h -> unmatchedDelivery.equals(h.getDeliveryId())
                        && "UNMATCHED".equals(h.getResult())));

        // 合法签名时早退分支仍按原语义返回 202
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(autoBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-early-auto-ok-" + System.nanoTime())
                        .header("X-Hub-Signature-256",
                                "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, autoBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("IGNORED"));
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(unmatchedBody)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "gh-early-miss-ok-" + System.nanoTime())
                        .header("X-Hub-Signature-256",
                                "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, unmatchedBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));
    }

    // ------------------------------------------------------------------ GitLab / Gitee / Gitea / generic

    @Test
    void gitlabGiteeGiteaAndGenericPlatformAuthentication() throws Exception {
        Fixture fixture = fixture("multi");
        Map<String, Object> pushRule = createRule(fixture, "multi-push", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        CreatedToken envToken = createToken("multi-env", "ENVIRONMENT", fixture.environment.getId());

        // GitLab X-Gitlab-Token
        String glBody = gitlabPushBody(fixture.project, "feature/gl", "glsha", "gluser");
        mockMvc.perform(post("/api/webhooks/gitlab")
                        .contentType(MediaType.APPLICATION_JSON).content(glBody)
                        .header("X-Gitlab-Event", "Push Hook")
                        .header("X-Gitlab-Event-UUID", "gl-1-" + System.nanoTime())
                        .header("X-Gitlab-Token", envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        assertEquals(1, tasksForRule(pushRule).size());
        assertEquals("gluser", tasksForRule(pushRule).get(0).getTriggerActor());
        lockRepository.deleteById(fixture.project.getId());
        // 错误 token → 401 SIGNATURE_FAILED
        mockMvc.perform(post("/api/webhooks/gitlab")
                        .contentType(MediaType.APPLICATION_JSON).content(glBody)
                        .header("X-Gitlab-Event", "Push Hook")
                        .header("X-Gitlab-Event-UUID", "gl-bad-" + System.nanoTime())
                        .header("X-Gitlab-Token", "wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));
        // GitLab ≥17.0 自定义 Authorization: Bearer
        mockMvc.perform(post("/api/webhooks/gitlab")
                        .contentType(MediaType.APPLICATION_JSON).content(glBody)
                        .header("X-Gitlab-Event", "Push Hook")
                        .header("X-Gitlab-Event-UUID", "gl-bearer-" + System.nanoTime())
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        assertEquals(2, tasksForRule(pushRule).size());
        lockRepository.deleteById(fixture.project.getId());

        // Gitee 密码模式
        String giteeBody = giteePushBody(fixture.project, "feature/gee", "geesha", "geeuser");
        mockMvc.perform(post("/api/webhooks/gitee")
                        .contentType(MediaType.APPLICATION_JSON).content(giteeBody)
                        .header("X-Gitee-Event", "Push Hook")
                        .header("X-Gitee-Delivery", "gee-pwd-" + System.nanoTime())
                        .header("X-Gitee-Token", envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        lockRepository.deleteById(fixture.project.getId());
        // Gitee 签名模式：X-Gitee-Timestamp + X-Gitee-Token
        long timestamp = System.currentTimeMillis();
        mockMvc.perform(post("/api/webhooks/gitee")
                        .contentType(MediaType.APPLICATION_JSON).content(giteeBody)
                        .header("X-Gitee-Event", "Push Hook")
                        .header("X-Gitee-Delivery", "gee-sig-" + System.nanoTime())
                        .header("X-Gitee-Timestamp", String.valueOf(timestamp))
                        .header("X-Gitee-Token", giteeSignature(envToken.raw, timestamp)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        lockRepository.deleteById(fixture.project.getId());
        // Gitee 时间戳超出 ±1h → 401
        long oldTs = System.currentTimeMillis() - 2 * 3600_000L;
        mockMvc.perform(post("/api/webhooks/gitee")
                        .contentType(MediaType.APPLICATION_JSON).content(giteeBody)
                        .header("X-Gitee-Event", "Push Hook")
                        .header("X-Gitee-Delivery", "gee-old-" + System.nanoTime())
                        .header("X-Gitee-Timestamp", String.valueOf(oldTs))
                        .header("X-Gitee-Token", giteeSignature(envToken.raw, oldTs)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));
        assertEquals(4, tasksForRule(pushRule).size());

        // Gitea X-Gitea-Signature HMAC hex
        String giteaBody = giteaPushBody(fixture.project, "feature/gt", "gtsha", "gtuser");
        mockMvc.perform(post("/api/webhooks/gitea")
                        .contentType(MediaType.APPLICATION_JSON).content(giteaBody)
                        .header("X-Gitea-Event", "push")
                        .header("X-Gitea-Delivery", "gt-sig-" + System.nanoTime())
                        .header("X-Gitea-Signature", WebhookSignatures.hmacSha256Hex(envToken.raw, giteaBody)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        lockRepository.deleteById(fixture.project.getId());
        // Gitea Bearer 自定义 Authorization
        mockMvc.perform(post("/api/webhooks/gitea")
                        .contentType(MediaType.APPLICATION_JSON).content(giteaBody)
                        .header("X-Gitea-Event", "push")
                        .header("X-Gitea-Delivery", "gt-bearer-" + System.nanoTime())
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        assertEquals(6, tasksForRule(pushRule).size());
        lockRepository.deleteById(fixture.project.getId());

        // Generic 必须 Authorization: Bearer；不接受自定义 X-OneBuild-Token
        String genericBody = genericPushBody(fixture.project, "feature/gen", "gensha", "ci", "gen-" + System.nanoTime());
        mockMvc.perform(post("/api/webhooks/generic")
                        .contentType(MediaType.APPLICATION_JSON).content(genericBody)
                        .header("X-OneBuild-Token", envToken.raw))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        mockMvc.perform(post("/api/webhooks/generic")
                        .contentType(MediaType.APPLICATION_JSON).content(genericBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        // 有效 bearer 但存在更具体环境令牌时，全局令牌 403
        CreatedToken global = createToken("multi-global", "GLOBAL", null);
        mockMvc.perform(post("/api/webhooks/generic")
                        .contentType(MediaType.APPLICATION_JSON).content(genericBody)
                        .header("Authorization", "Bearer " + global.raw))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.result").value("SIGNATURE_FAILED"));
        // 环境令牌正确 → 202 建任务
        mockMvc.perform(post("/api/webhooks/generic")
                        .contentType(MediaType.APPLICATION_JSON).content(genericBody)
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        assertEquals(7, tasksForRule(pushRule).size());
        MergeTask latest = tasksForRule(pushRule).stream()
                .max(Comparator.comparing(MergeTask::getId)).orElseThrow();
        assertEquals("feature/gen", latest.getTriggerBranch());
        assertEquals("gensha", latest.getTriggerCommitSha());
        assertEquals("ci", latest.getTriggerActor());
    }

    // ------------------------------------------------------------------ Open API

    @Test
    void openApiStatusMatrixPriorityAndRuleBoundedExecution() throws Exception {
        Fixture fixture = fixture("open");
        Map<String, Object> pushRule = createRule(fixture, "open-push", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        String ruleId = String.valueOf(pushRule.get("id"));
        CreatedToken envToken = createToken("open-env", "ENVIRONMENT", fixture.environment.getId());
        CreatedToken projectToken = createToken("open-project", "PROJECT", fixture.project.getId());
        CreatedToken globalToken = createToken("open-global", "GLOBAL", null);

        String okBody = openBody(ruleId, fixture.project.getId(), "feature/login", null, "a1b2c3d",
                "ci-bot", Map.of("changeId", "CHG-2026-001"));

        // 401：缺令牌 / 非 Bearer / 自定义头 / 未知令牌
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Basic " + envToken.raw))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("X-OneBuild-Token", envToken.raw))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Bearer glo_Aa1Bb2Cc3Dd4Ee5"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));

        // 400：ruleId 非数字 / 越界；404：规则不存在
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openBody("abc", fixture.project.getId(), "feature/login", null, null, null, null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openBody("99999999999999999999", fixture.project.getId(),
                                "feature/login", null, null, null, null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openBody("123456789012345678", fixture.project.getId(),
                                "feature/login", null, null, null, null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data.result").value("UNMATCHED"));

        // 403：环境令牌存在时，项目/全局低层级令牌失效
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Bearer " + projectToken.raw))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Bearer " + globalToken.raw))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));

        // 400：branch 不匹配规则过滤（不绕过规则）；projectId 与规则不一致
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openBody(ruleId, fixture.project.getId(), "other/branch", null, null, null, null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openBody(ruleId, 99999999L, "feature/login", null, null, null, null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));

        // 停用规则 400
        ruleService.setEnabled(Long.parseLong(ruleId), false);
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));
        ruleService.setEnabled(Long.parseLong(ruleId), true);

        // 202 成功：任务来源 OPEN_API、历史、params、雪花 ID 字符串
        MvcResult success = mockMvc.perform(post("/api/open/trigger")
                        .contentType(MediaType.APPLICATION_JSON).content(okBody)
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andExpect(jsonPath("$.data.source").value("OPEN_API"))
                .andExpect(jsonPath("$.data.ruleId").value(ruleId))
                .andExpect(jsonPath("$.data.taskId").isNumber())
                .andReturn();
        Map<String, Object> successData = data(success);
        String historyId = String.valueOf(successData.get("historyId"));
        assertTrue(historyId.matches("\\d{17,19}"), "historyId 应为雪花字符串: " + historyId);
        long taskId = ((Number) successData.get("taskId")).longValue();
        MergeTask task = taskRepository.findById(taskId).orElseThrow();
        assertEquals("TRIGGER", task.getTaskType());
        assertEquals("OPEN_API", task.getTriggerSource());
        assertEquals(Long.parseLong(ruleId), task.getTriggerRuleId());
        assertEquals("open-push", task.getTriggerRuleName());
        assertEquals("PUSH", task.getTriggerEventType());
        assertEquals("feature/login", task.getTriggerBranch());
        assertEquals("a1b2c3d", task.getTriggerCommitSha());
        assertEquals("ci-bot", task.getTriggerActor());
        assertNotNull(task.getTriggerParams());
        assertTrue(task.getTriggerParams().contains("CHG-2026-001"));
        assertEquals("feature/login", task.getSourceBranches());
        TriggerHistory history = historyRepository.findById(Long.parseLong(historyId)).orElseThrow();
        assertEquals("OPEN_API", history.getSource());
        assertEquals("PUSH", history.getEventType());
        assertEquals("TASK_CREATED", history.getResult());
        assertEquals(taskId, history.getTaskId());
        assertEquals(Long.parseLong(ruleId), history.getRuleId());
        lockRepository.deleteById(fixture.project.getId());

        // 规则固定来源集合不被请求 branch 覆盖（请求 branch 仅作为事件参数/写入 triggerBranch）
        Map<String, Object> fixedRule = createRule(fixture, "open-fixed", List.of("feature/fixed"), "PUSH",
                "feature/*", null, null, null, null);
        MvcResult fixedResult = mockMvc.perform(post("/api/open/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(openBody(String.valueOf(fixedRule.get("id")), fixture.project.getId(),
                                "feature/other", null, null, "ci", null))
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andReturn();
        long fixedTaskId = ((Number) data(fixedResult).get("taskId")).longValue();
        MergeTask fixedTask = taskRepository.findById(fixedTaskId).orElseThrow();
        assertEquals("feature/fixed", fixedTask.getSourceBranches(), "任务来源分支必须取规则集合");
        assertEquals("feature/other", fixedTask.getTriggerBranch());

        // 409 忙碌跳过：新项目+锁，历史 BUSY_SKIPPED，不创建任务
        Fixture busyFixture = fixture("open-busy");
        Map<String, Object> busyRule = createRule(busyFixture, "open-busy-rule", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(busyFixture.project.getId());
        lock.setTaskId(888888L);
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        try {
            mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                            .content(openBody(String.valueOf(busyRule.get("id")), busyFixture.project.getId(),
                                    "feature/a", null, null, "ci", null))
                            .header("Authorization", "Bearer " + globalToken.raw))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.data.status").value("BUSY_SKIPPED"))
                    .andExpect(jsonPath("$.data.source").value("OPEN_API"));
            assertTrue(tasksForRule(busyRule).isEmpty(), "忙碌跳过不得创建任务");
            List<TriggerHistory> busyHistories = historiesForRule(busyRule);
            assertEquals(1, busyHistories.size());
            assertEquals("BUSY_SKIPPED", busyHistories.get(0).getResult());
            assertEquals("OPEN_API", busyHistories.get(0).getSource());
        } finally {
            lockRepository.deleteById(busyFixture.project.getId());
        }
    }

    @Test
    void webhookBusyReturns409AndRecordsBusySkippedHistory() throws Exception {
        Fixture fixture = fixture("webhook-busy");
        Map<String, Object> rule = createRule(fixture, "webhook-busy-rule", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        CreatedToken global = createToken("webhook-busy-global", "GLOBAL", null);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(fixture.project.getId());
        lock.setTaskId(777777L);
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        lockRepository.saveAndFlush(lock);
        try {
            String body = githubPushBody(fixture.project, "feature/busy", "busysha", "alice");
            mockMvc.perform(post("/api/webhooks/github")
                            .contentType(MediaType.APPLICATION_JSON).content(body)
                            .header("X-GitHub-Event", "push")
                            .header("X-GitHub-Delivery", "gh-busy-" + System.nanoTime())
                            .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(global.raw, body)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.data.status").value("BUSY_SKIPPED"))
                    .andExpect(jsonPath("$.data.history.result").value("BUSY_SKIPPED"));
            assertTrue(tasksForRule(rule).isEmpty(), "Webhook 忙碌跳过不得创建任务");
            List<TriggerHistory> histories = historiesForRule(rule);
            assertEquals(1, histories.size());
            assertEquals("BUSY_SKIPPED", histories.get(0).getResult());
            assertEquals("WEBHOOK", histories.get(0).getSource());
        } finally {
            lockRepository.deleteById(fixture.project.getId());
        }
    }

    // ------------------------------------------------------------------ Cron scheduler

    @Test
    void pushRuleWithoutBranchFilterMatchesSourceBranchesOnly() throws Exception {
        Fixture fixture = fixture("push-src");
        Map<String, Object> rule = createRule(fixture, "push-src-rule", List.of("feature/a"), "PUSH",
                null, null, null, null, null);
        CreatedToken envToken = createToken("push-src-env", "ENVIRONMENT", fixture.environment.getId());

        String bodyA = githubPushBody(fixture.project, "feature/a", "srca", "alice");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(bodyA)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "src-a-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, bodyA)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"));
        List<MergeTask> tasks = tasksForRule(rule);
        assertEquals(1, tasks.size());
        assertEquals("feature/a", tasks.get(0).getSourceBranches());
        lockRepository.deleteById(fixture.project.getId());

        String bodyB = githubPushBody(fixture.project, "feature/b", "srcb", "alice");
        mockMvc.perform(post("/api/webhooks/github")
                        .contentType(MediaType.APPLICATION_JSON).content(bodyB)
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "src-b-" + System.nanoTime())
                        .header("X-Hub-Signature-256", "sha256=" + WebhookSignatures.hmacSha256Hex(envToken.raw, bodyB)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("UNMATCHED"));
        assertEquals(1, tasksForRule(rule).size(), "未命中来源分支集合的推送不得触发");

        String openBad = openBody(String.valueOf(rule.get("id")), fixture.project.getId(),
                "feature/b", null, null, "ci", null);
        mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON).content(openBad)
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.result").value("ERROR"));

        String openOk = openBody(String.valueOf(rule.get("id")), fixture.project.getId(),
                "feature/a", null, "srcsha", "ci", null);
        MvcResult ok = mockMvc.perform(post("/api/open/trigger").contentType(MediaType.APPLICATION_JSON)
                        .content(openOk)
                        .header("Authorization", "Bearer " + envToken.raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andReturn();
        long taskId = ((Number) data(ok).get("taskId")).longValue();
        MergeTask task = taskRepository.findById(taskId).orElseThrow();
        assertEquals("feature/a", task.getSourceBranches());
        assertEquals("feature/a", task.getTriggerBranch());
    }

    @Test
    void projectTokenEnvironmentRestrictionEnforcedForOpenApi() throws Exception {
        Fixture fixture = fixture("open-env-restrict");
        Environment envB = new Environment();
        String suffix = String.valueOf(System.nanoTime());
        envB.setName("open-env-restrict-b-" + suffix);
        envB.setEnvKey("env-b-" + suffix);
        envB.setEnvJson("{}");
        envB.setSortNo(0);
        envB.setEnabled(true);
        envB.setDeleteBatchId(0L);
        envB.setCreatedAt(LocalDateTime.now());
        envB.setUpdatedAt(LocalDateTime.now());
        envB = environmentRepository.saveAndFlush(envB);

        Map<String, Object> ruleA = createRule(fixture, "open-restrict-a", List.of(), "PUSH",
                "feature/*", null, null, null, null);
        Map<String, Object> ruleB = ruleService.create(new TriggerRuleService.RuleInput(
                "open-restrict-b", envB.getId(), fixture.project.getId(), List.of(), "PUSH",
                "feature/*", null, null, null, null, true));
        Map<String, Object> tokenView = tokenService.create("open-restrict-token", "PROJECT",
                fixture.project.getId(), List.of(fixture.environment.getId()), null);
        String raw = String.valueOf(tokenView.get("token"));

        // 环境 A 在限定集合内 → 202 创建任务
        MvcResult ok = mockMvc.perform(post("/api/open/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(openBody(String.valueOf(ruleA.get("id")), fixture.project.getId(),
                                "feature/a", null, null, "ci", null))
                        .header("Authorization", "Bearer " + raw))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("TASK_CREATED"))
                .andReturn();
        assertNotNull(ok);
        lockRepository.deleteById(fixture.project.getId());

        // 环境 B 不在限定集合内 → 403 AUTH_FAILED，不创建任务
        mockMvc.perform(post("/api/open/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(openBody(String.valueOf(ruleB.get("id")), fixture.project.getId(),
                                "feature/a", null, null, "ci", null))
                        .header("Authorization", "Bearer " + raw))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.result").value("AUTH_FAILED"));
        assertTrue(tasksForRule(ruleB).isEmpty(), "项目令牌限定环境外不得触发");
    }

    @Test
    void cronSchedulerFiresAndRecordsTriggerHistory() throws Exception {
        Fixture fixture = fixture("cron");
        Map<String, Object> rule = createRule(fixture, "cron-every-second", List.of(), "CRON",
                null, null, null, null, "* * * * * *");
        long ruleId = Long.parseLong(String.valueOf(rule.get("id")));
        try {
            TriggerHistory fired = null;
            long deadline = System.currentTimeMillis() + 8000L;
            while (System.currentTimeMillis() < deadline) {
                List<TriggerHistory> found = historiesForRule(rule);
                if (!found.isEmpty()) {
                    fired = found.get(0);
                    break;
                }
                Thread.sleep(100L);
            }
            assertNotNull(fired, "Cron 调度应在 8 秒内触发并写入历史");
            assertEquals("CRON", fired.getSource());
            assertEquals("CRON", fired.getEventType());
            assertEquals("TASK_CREATED", fired.getResult());
            assertNotNull(fired.getTaskId());
            MergeTask task = taskRepository.findById(fired.getTaskId()).orElseThrow();
            assertEquals("CRON", task.getTriggerSource());
            assertEquals(ruleId, task.getTriggerRuleId());
            assertEquals("cron", task.getTriggerActor());
        } finally {
            ruleService.setEnabled(ruleId, false);
        }
        // 停用后不应继续触发（等待超过一个秒级周期）
        Thread.sleep(1200L);
        int countAfterDisable = historiesForRule(rule).size();
        Thread.sleep(1500L);
        assertEquals(countAfterDisable, historiesForRule(rule).size(), "停用后 Cron 不再触发");
    }

    // ------------------------------------------------------------------ helpers

    private record Fixture(Project project, Environment environment) {
    }

    private record CreatedToken(long id, String raw, String name) {
    }

    private Fixture fixture(String prefix) {
        String suffix = String.valueOf(System.nanoTime());
        Project project = new Project();
        project.setName(prefix + "-" + suffix);
        project.setRepoUrl("https://git.example.test/group/" + prefix + "-" + suffix);
        project.setRepoType("GIT_HTTP");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projectRepository.saveAndFlush(project);

        Environment environment = new Environment();
        environment.setName(prefix + "-env-" + suffix);
        environment.setEnvKey("env-" + suffix);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        environment = environmentRepository.saveAndFlush(environment);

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

    private Map<String, Object> createRule(Fixture fixture, String name, List<String> sources, String eventType,
                                           String branchFilter, String tagFilter, String mrSourceFilter,
                                           String mrTargetFilter, String cronExpression) {
        return ruleService.create(new TriggerRuleService.RuleInput(name, fixture.environment.getId(),
                fixture.project.getId(), sources, eventType, branchFilter, tagFilter, mrSourceFilter,
                mrTargetFilter, cronExpression, true));
    }

    private CreatedToken createToken(String name, String scopeType, Long scopeId) {
        Map<String, Object> view = tokenService.create(name, scopeType, scopeId, null);
        return new CreatedToken(Long.parseLong(String.valueOf(view.get("id"))),
                String.valueOf(view.get("token")), name);
    }

    private List<TriggerHistory> historiesForRule(Map<String, Object> rule) {
        long ruleId = Long.parseLong(String.valueOf(rule.get("id")));
        return historyRepository.findAll().stream()
                .filter(h -> h.getRuleId() != null && h.getRuleId() == ruleId)
                .toList();
    }

    private List<MergeTask> tasksForRule(Map<String, Object> rule) {
        long ruleId = Long.parseLong(String.valueOf(rule.get("id")));
        return taskRepository.findAll().stream()
                .filter(t -> t.getTriggerRuleId() != null && t.getTriggerRuleId() == ruleId)
                .toList();
    }

    private String githubPushBody(Project project, String branch, String commit, String actor) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + branch);
        body.put("after", commit);
        body.put("repository", githubRepo(project));
        body.put("pusher", Map.of("name", actor));
        body.put("sender", Map.of("login", actor));
        return objectMapper.writeValueAsString(body);
    }

    private String githubTagBody(Project project, String tag, String commit, String actor) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/tags/" + tag);
        body.put("after", commit);
        body.put("repository", githubRepo(project));
        body.put("pusher", Map.of("name", actor));
        body.put("sender", Map.of("login", actor));
        return objectMapper.writeValueAsString(body);
    }

    private String githubMrBody(Project project, int number, String source, String target,
                                String mergeSha, String actor) throws Exception {
        Map<String, Object> pr = new LinkedHashMap<>();
        pr.put("number", number);
        pr.put("merged", true);
        pr.put("merge_commit_sha", mergeSha);
        pr.put("head", Map.of("ref", source));
        pr.put("base", Map.of("ref", target));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "closed");
        body.put("pull_request", pr);
        body.put("repository", githubRepo(project));
        body.put("sender", Map.of("login", actor));
        return objectMapper.writeValueAsString(body);
    }

    private Map<String, Object> githubRepo(Project project) {
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("html_url", project.getRepoUrl());
        repo.put("clone_url", project.getRepoUrl() + ".git");
        repo.put("full_name", "group/" + project.getName());
        return repo;
    }

    private String gitlabPushBody(Project project, String branch, String commit, String actor) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("object_kind", "push");
        body.put("ref", "refs/heads/" + branch);
        body.put("after", commit);
        body.put("user", Map.of("username", actor));
        body.put("project", Map.of("web_url", project.getRepoUrl(),
                "path_with_namespace", "group/" + project.getName()));
        return objectMapper.writeValueAsString(body);
    }

    private String giteePushBody(Project project, String branch, String commit, String actor) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + branch);
        body.put("after", commit);
        body.put("project", Map.of("html_url", project.getRepoUrl(),
                "path_with_namespace", "group/" + project.getName()));
        body.put("pusher", Map.of("name", actor));
        body.put("user", Map.of("name", actor));
        return objectMapper.writeValueAsString(body);
    }

    private String giteaPushBody(Project project, String branch, String commit, String actor) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", "refs/heads/" + branch);
        body.put("after", commit);
        body.put("repository", Map.of("html_url", project.getRepoUrl(),
                "full_name", "group/" + project.getName()));
        body.put("pusher", Map.of("username", actor));
        body.put("sender", Map.of("login", actor));
        return objectMapper.writeValueAsString(body);
    }

    private String genericPushBody(Project project, String branch, String commit, String actor, String delivery)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.getId());
        body.put("eventType", "PUSH");
        body.put("branch", branch);
        body.put("commit", commit);
        body.put("actor", actor);
        body.put("deliveryId", delivery);
        return objectMapper.writeValueAsString(body);
    }

    private String openBody(String ruleId, Long projectId, String branch, String tag, String commit,
                            String actor, Map<String, Object> params) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ruleId", ruleId);
        if (projectId != null) body.put("projectId", projectId);
        if (branch != null) body.put("branch", branch);
        if (tag != null) body.put("tag", tag);
        if (commit != null) body.put("commit", commit);
        if (actor != null) body.put("actor", actor);
        if (params != null) body.put("params", params);
        return objectMapper.writeValueAsString(body);
    }

    private Map<String, Object> data(MvcResult result) throws Exception {
        Map<String, Object> envelope = objectMapper.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) envelope.get("data");
        return payload;
    }

    private static String giteeSignature(String secret, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String message = timestamp + "\n" + secret;
        byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        String base64 = Base64.getEncoder().encodeToString(digest);
        return URLEncoder.encode(base64, StandardCharsets.UTF_8);
    }
}
