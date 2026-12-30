package com.onebuild.token;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onebuild.audit.AuditLogRepository;
import com.onebuild.common.ApiException;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.triggerrule.TriggerRuleService;
import com.onebuild.webhook.WebhookSignatures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.5 多级令牌集成验收：格式/掩码/多次查看/等值搜索/过期吊销/三级优先级/审计不泄露明文。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint25-token/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint25-token/workspace-root",
        "test.context=sprint25-token"})
@AutoConfigureMockMvc
class Sprint25TokenIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint25-token").toAbsolutePath().normalize();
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
    private TriggerTokenService tokenService;
    @Autowired
    private TriggerTokenRepository tokenRepository;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private EnvironmentRepository environmentRepository;
    @Autowired
    private AuditLogRepository auditLogRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private TriggerRuleService ruleService;

    @BeforeEach
    void resetTokens() {
        tokenRepository.deleteAll();
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void createListMaskPlaintextRepeatedlyAndExactSearch() throws Exception {
        Map<String, Object> created = createToken("ci-global", "GLOBAL", null, null);
        String id = String.valueOf(created.get("id"));
        String raw = String.valueOf(created.get("token"));

        assertTrue(id.matches("\\d{17,19}"), "雪花 ID 应序列化为数字字符串: " + id);
        assertTrue(Long.parseLong(id) > 9_007_199_254_740_992L, "雪花 ID 应超过 2^53");
        assertTrue(raw.matches("^glo_(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])[A-Za-z0-9]{15}$"),
                "全局令牌固定格式: " + raw);
        assertEquals("glo_", created.get("tokenPrefix"));
        assertEquals("glo_" + "*".repeat(15), created.get("tokenMasked"));
        assertEquals("ACTIVE", created.get("status"));

        // 列表/关键字搜索默认仅返回掩码，不包含明文 token 字段
        MvcResult listResult = mockMvc.perform(post("/api/trigger-tokens/search").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"keyword\":\"ci-global\",\"page\":0,\"size\":20}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(id))
                .andExpect(jsonPath("$.data.items[0].tokenMasked").value("glo_" + "*".repeat(15)))
                .andExpect(jsonPath("$.data.items[0].token").doesNotExist())
                .andReturn();
        assertFalse(listResult.getResponse().getContentAsString(StandardCharsets.UTF_8).contains(raw),
                "列表响应不得出现明文令牌");

        // 完整值精确等值搜索：大小写敏感、完整 19 位、trim 后匹配、不可模糊/部分
        assertSearchTotal("{\"token\":\"" + raw + "\"}", 1);
        assertSearchTotal("{\"token\":\"  " + raw + "  \"}", 1);
        assertSearchTotal("{\"token\":\"" + raw.toLowerCase() + "\"}", 0);
        assertSearchTotal("{\"token\":\"" + raw.substring(0, 12) + "\"}", 0);
        assertSearchTotal("{\"token\":\"not-a-token\"}", 0);
        assertSearchTotal("{\"token\":\"" + raw + "\",\"scopeType\":\"GLOBAL\",\"status\":\"ACTIVE\"}", 1);
        assertSearchTotal("{\"token\":\"" + raw + "\",\"scopeType\":\"PROJECT\"}", 0);

        // 管理员可多次查看明文，无额外确认；响应 Cache-Control: no-store
        for (int i = 0; i < 2; i++) {
            MvcResult plain = mockMvc.perform(get("/api/trigger-tokens/" + id + "/plaintext"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.data.id").value(id))
                    .andExpect(jsonPath("$.data.token").value(raw))
                    .andReturn();
            assertNotNull(plain.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }

        // 吊销后失效、状态可筛，明文仍可查看（不删除），但不影响历史等值搜索
        mockMvc.perform(post("/api/trigger-tokens/" + id + "/revoke").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REVOKED"));
        assertSearchTotal("{\"token\":\"" + raw + "\",\"status\":\"REVOKED\"}", 1);
        assertEquals(403, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer " + raw)).getHttpStatus());

        // 删除后按令牌值搜索为空，且审计详情不含明文
        mockMvc.perform(delete("/api/trigger-tokens/" + id).with(csrf()))
                .andExpect(status().isOk());
        assertSearchTotal("{\"token\":\"" + raw + "\"}", 0);
        List<String> details = jdbcTemplate.queryForList(
                "select detail from audit_log where target_type = 'TOKEN' and target_id = ?",
                String.class, id);
        assertFalse(details.isEmpty(), "令牌操作应写审计");
        assertTrue(details.stream().noneMatch(d -> d != null && d.contains(raw)),
                "审计详情不得包含令牌明文");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void scopeBindingValidationPrefixAndSnowflakeIds() throws Exception {
        Project project = newProject("tk-scope");
        Environment environment = newEnvironment("tk-scope-env");
        Map<String, Object> global = createToken("g", "GLOBAL", null, null);
        assertTrue(String.valueOf(global.get("token")).startsWith("glo_"));
        Map<String, Object> projectToken = createToken("p", "PROJECT", project.getId(), null);
        assertTrue(String.valueOf(projectToken.get("token")).startsWith("pro_"));
        assertEquals("pro_" + "*".repeat(15), projectToken.get("tokenMasked"));
        Map<String, Object> envToken = createToken("e", "ENVIRONMENT", environment.getId(), null);
        assertTrue(String.valueOf(envToken.get("token")).startsWith("env_"));
        assertEquals("env_" + "*".repeat(15), envToken.get("tokenMasked"));

        // 非法绑定组合 400
        expectCreateBadRequest("{\"name\":\"bad1\",\"scopeType\":\"GLOBAL\",\"scopeId\":" + project.getId() + "}");
        expectCreateBadRequest("{\"name\":\"bad2\",\"scopeType\":\"PROJECT\"}");
        expectCreateBadRequest("{\"name\":\"bad3\",\"scopeType\":\"ENVIRONMENT\",\"scopeId\":99999999}");
        expectCreateBadRequest("{\"name\":\"bad4\",\"scopeType\":\"PERSONAL\"}");
        expectCreateBadRequest("{\"name\":\"bad5\",\"scopeType\":\"GLOBAL\",\"expiresAt\":\"2020-01-01 00:00:00\"}");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void priorityEnvironmentOverProjectOverGlobalWithRotationAndExpiry() throws Exception {
        Project project = newProject("tk-prio");
        Project otherProject = newProject("tk-prio-other");
        Environment env = newEnvironment("tk-prio-env");
        Environment otherEnv = newEnvironment("tk-prio-other-env");

        Map<String, Object> global = createToken("prio-global", "GLOBAL", null, null);
        TriggerToken globalToken = tokenService.requireToken(Long.parseLong(String.valueOf(global.get("id"))));
        assertTrue(tokenService.effectiveTokens(project.getId(), env.getId()).stream()
                .anyMatch(t -> t.getId().equals(globalToken.getId())), "仅全局时全局生效");

        Map<String, Object> projectCreated = createToken("prio-project", "PROJECT", project.getId(), null);
        TriggerToken projectToken = tokenService.requireToken(Long.parseLong(String.valueOf(projectCreated.get("id"))));
        assertEquals(List.of(projectToken.getId()), tokenService.effectiveTokens(project.getId(), env.getId())
                .stream().map(TriggerToken::getId).toList(), "存在项目令牌时仅项目级生效");
        assertTrue(tokenService.isEffectiveFor(projectToken, project.getId(), env.getId()));
        assertFalse(tokenService.isEffectiveFor(globalToken, project.getId(), env.getId()),
                "更具体层级存在有效令牌时全局令牌失效");

        Map<String, Object> envCreated = createToken("prio-env-1", "ENVIRONMENT", env.getId(), null);
        Map<String, Object> envCreated2 = createToken("prio-env-2", "ENVIRONMENT", env.getId(), null);
        TriggerToken envToken = tokenService.requireToken(Long.parseLong(String.valueOf(envCreated.get("id"))));
        TriggerToken envToken2 = tokenService.requireToken(Long.parseLong(String.valueOf(envCreated2.get("id"))));
        List<Long> effectiveEnvIds = tokenService.effectiveTokens(project.getId(), env.getId())
                .stream().map(TriggerToken::getId).sorted().toList();
        assertEquals(List.of(envToken.getId(), envToken2.getId()).stream().sorted().toList(), effectiveEnvIds,
                "同级多令牌轮换均应生效");
        assertTrue(tokenService.isEffectiveFor(envToken, project.getId(), env.getId()));
        assertTrue(tokenService.isEffectiveFor(envToken2, project.getId(), env.getId()));
        assertFalse(tokenService.isEffectiveFor(projectToken, project.getId(), env.getId()),
                "环境级存在有效令牌时项目级失效");

        // 另一环境无环境令牌 → 回退项目级（因为该项目有项目令牌，全局仍被压制）
        assertEquals(List.of(projectToken.getId()), tokenService.effectiveTokens(project.getId(), otherEnv.getId())
                .stream().map(TriggerToken::getId).toList(), "目标环境无环境令牌时项目级生效");
        // 其它项目无项目/环境令牌 → 全局
        assertTrue(tokenService.effectiveTokens(otherProject.getId(), otherEnv.getId()).stream()
                .anyMatch(t -> t.getId().equals(globalToken.getId())));

        // 过期环境令牌不算有效：两个环境令牌都过期后回退到项目级
        tokenService.revoke(envToken.getId());
        tokenService.revoke(envToken2.getId());
        assertEquals(List.of(projectToken.getId()), tokenService.effectiveTokens(project.getId(), env.getId())
                .stream().map(TriggerToken::getId).toList(), "吊销后回退项目级");
        tokenService.revoke(projectToken.getId());
        assertTrue(tokenService.effectiveTokens(project.getId(), env.getId()).stream()
                .anyMatch(t -> t.getId().equals(globalToken.getId())), "项目级失效后回退全局");

        // 过期令牌：手工把 expires_at 改为过去，状态 EXPIRED 且认证 403 / 不可用为有效令牌
        Map<String, Object> expiring = createToken("prio-expiring", "GLOBAL", null, null);
        TriggerToken expiringEntity = tokenService.requireToken(Long.parseLong(String.valueOf(expiring.get("id"))));
        expiringEntity.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        tokenRepository.saveAndFlush(expiringEntity);
        ApiException expired = assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer " + expiring.get("token")));
        assertEquals(403, expired.getHttpStatus());
        assertSearchTotal("{\"status\":\"EXPIRED\"}", 1);
        // 清理：吊销剩余环境/全局令牌后目标无有效令牌
        tokenService.revoke(globalToken.getId());
        tokenRepository.delete(expiringEntity);
        assertTrue(tokenService.effectiveTokens(project.getId(), env.getId()).isEmpty(),
                "均无有效令牌时返回空");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void projectTokenCanRestrictEnvironments() throws Exception {
        Project project = newProject("tk-env-scope");
        Project project2 = newProject("tk-env-scope-2");
        Environment envA = newEnvironment("tk-env-a");
        Environment envB = newEnvironment("tk-env-b");
        Environment envC = newEnvironment("tk-env-c");

        Map<String, Object> globalView = createToken("env-scope-global", "GLOBAL", null, null);
        TriggerToken global = tokenService.requireToken(idOf(globalView));
        Map<String, Object> allView = createToken("env-scope-project-all", "PROJECT", project.getId(), null);
        TriggerToken allToken = tokenService.requireToken(idOf(allView));
        assertEquals(List.of(), longs(allView.get("environmentIds")));
        assertEquals(project.getName() + " (#" + project.getId() + ")", allView.get("scopeLabel"));

        Map<String, Object> restrictedView = createToken("env-scope-project-restricted", "PROJECT",
                project.getId(), null, List.of(envB.getId(), envA.getId(), envA.getId()));
        assertEquals(List.of(envA.getId(), envB.getId()), longs(restrictedView.get("environmentIds")));
        String restrictedLabel = String.valueOf(restrictedView.get("scopeLabel"));
        assertTrue(restrictedLabel.contains(project.getName()) && restrictedLabel.contains(envA.getName())
                        && restrictedLabel.contains(envB.getName()) && !restrictedLabel.contains(envC.getName()),
                "scopeLabel 应包含限定环境名称: " + restrictedLabel);
        TriggerToken restricted = tokenService.requireToken(idOf(restrictedView));

        Map<String, Object> envCView = createToken("env-scope-project-env-c", "PROJECT", project2.getId(),
                null, List.of(envC.getId()));
        TriggerToken envCToken = tokenService.requireToken(idOf(envCView));

        // 同一项目多个项目级令牌：不限定环境的对全部环境生效；限定环境的仅对所选环境生效
        List<Long> effectiveA = ids(tokenService.effectiveTokens(project.getId(), envA.getId()));
        assertEquals(List.of(allToken.getId(), restricted.getId()).stream().sorted().toList(), effectiveA);
        assertEquals(List.of(allToken.getId()), ids(tokenService.effectiveTokens(project.getId(), envC.getId())),
                "限定环境令牌不涵盖其它环境，同项目未限定令牌仍生效");
        assertFalse(tokenService.isEffectiveFor(global, project.getId(), envA.getId()),
                "项目级存在有效令牌时全局令牌失效");
        assertTrue(tokenService.isEffectiveFor(restricted, project.getId(), envA.getId()));
        assertFalse(tokenService.isEffectiveFor(restricted, project.getId(), envC.getId()));

        // project2 仅在 envC 有项目令牌；其它环境回退全局
        assertEquals(List.of(envCToken.getId()), ids(tokenService.effectiveTokens(project2.getId(), envC.getId())));
        assertTrue(tokenService.isEffectiveFor(global, project2.getId(), envA.getId()),
                "项目令牌限定了环境时，非限定环境回退全局令牌");
        assertFalse(tokenService.isEffectiveFor(global, project2.getId(), envC.getId()));

        // 搜索关键字可命中限定环境名称（scopeLabel）
        assertSearchTotal("{\"keyword\":\"" + envC.getName() + "\"}", 1);

        // 仅项目令牌可限定环境；引用不存在环境 400
        expectCreateBadRequest("{\"name\":\"bad-env-global\",\"scopeType\":\"GLOBAL\",\"environmentIds\":["
                + envA.getId() + "]}");
        expectCreateBadRequest("{\"name\":\"bad-env-scope\",\"scopeType\":\"ENVIRONMENT\",\"scopeId\":"
                + envA.getId() + ",\"environmentIds\":[" + envA.getId() + "]}");
        expectCreateBadRequest("{\"name\":\"bad-env-missing\",\"scopeType\":\"PROJECT\",\"scopeId\":"
                + project2.getId() + ",\"environmentIds\":[99999999]}");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void tokenSnippetsCopyAsCurlForAllPlatforms() throws Exception {
        Project project = newProject("tk-snippet");
        Environment env = newEnvironment("tk-snippet-env");
        Map<String, Object> rule = ruleService.create(new TriggerRuleService.RuleInput(
                "tk-snippet-rule", env.getId(), project.getId(), List.of("feature/demo"), "PUSH",
                "feature/*", null, null, null, null, true));
        String ruleId = String.valueOf(rule.get("id"));
        Map<String, Object> tokenView = createToken("snippet-token", "PROJECT", project.getId(), null,
                List.of(env.getId()));
        String tokenId = String.valueOf(tokenView.get("id"));
        String raw = String.valueOf(tokenView.get("token"));

        MvcResult result = mockMvc.perform(get("/api/trigger-tokens/" + tokenId + "/snippets")
                        .param("origin", "http://127.0.0.1:18086"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.github").isString())
                .andExpect(jsonPath("$.data.gitlab").isString())
                .andExpect(jsonPath("$.data.gitee").isString())
                .andExpect(jsonPath("$.data.gitea").isString())
                .andExpect(jsonPath("$.data.generic").isString())
                .andExpect(jsonPath("$.data.openapi").isString())
                .andReturn();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) objectMapper.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class).get("data");
        assertEquals(6, data.size());
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String snippet = String.valueOf(entry.getValue());
            assertTrue(snippet.startsWith("curl -X POST 'http://127.0.0.1:18086/api/"),
                    entry.getKey() + " 应以 Linux curl 开头: " + snippet);
            assertTrue(snippet.contains("\\\n  -H '"), entry.getKey() + " 应使用反斜杠续行 + LF: " + snippet);
            assertFalse(snippet.contains("\r"), entry.getKey() + " 不得包含 CRLF");
        }
        String github = String.valueOf(data.get("github"));
        assertTrue(github.contains("/api/webhooks/github"));
        assertTrue(github.contains("X-GitHub-Event: push"));
        String githubBody = extractBody(github);
        assertTrue(github.contains("X-Hub-Signature-256: sha256="
                + WebhookSignatures.hmacSha256Hex(raw, githubBody)), "GitHub 签名应与示例 body 匹配");
        assertTrue(String.valueOf(data.get("gitlab")).contains("X-Gitlab-Token: " + raw));
        assertTrue(String.valueOf(data.get("gitlab")).contains("/api/webhooks/gitlab"));
        assertTrue(String.valueOf(data.get("gitee")).contains("X-Gitee-Token: " + raw));
        assertTrue(String.valueOf(data.get("gitee")).contains("/api/webhooks/gitee"));
        String gitea = String.valueOf(data.get("gitea"));
        assertTrue(gitea.contains("X-Gitea-Signature: "
                + WebhookSignatures.hmacSha256Hex(raw, extractBody(gitea))), "Gitea 签名应与示例 body 匹配");
        String generic = String.valueOf(data.get("generic"));
        assertTrue(generic.contains("Authorization: Bearer " + raw));
        assertTrue(generic.contains("\"projectId\":" + project.getId()));
        String openapi = String.valueOf(data.get("openapi"));
        assertTrue(openapi.contains("/api/open/trigger"));
        assertTrue(openapi.contains("Authorization: Bearer " + raw));
        assertTrue(openapi.contains("\"ruleId\":\"" + ruleId + "\""));
        assertTrue(openapi.contains("\n  -H '"), "开放 API curl 应使用 Linux 换行续行");

        // 未知令牌 404
        mockMvc.perform(get("/api/trigger-tokens/99999999/snippets"))
                .andExpect(status().isNotFound());
        // 不产生含明文的审计记录
        List<String> details = jdbcTemplate.queryForList("select detail from audit_log where target_type = 'TOKEN'",
                String.class);
        assertTrue(details.stream().noneMatch(d -> d != null && d.contains(raw)),
                "snippets 不应写含明文令牌的审计");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void bearerAuthenticationErrorMatrix() throws Exception {
        Map<String, Object> created = createToken("auth-matrix", "GLOBAL", null, null);
        String raw = String.valueOf(created.get("token"));
        assertEquals(401, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer(null)).getHttpStatus());
        assertEquals(401, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("")).getHttpStatus());
        assertEquals(401, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Basic " + raw)).getHttpStatus());
        assertEquals(401, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer " + raw.substring(0, 10))).getHttpStatus());
        assertEquals(401, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer glo_aaaaaaaaaaaaaaa")).getHttpStatus());
        TriggerToken token = tokenService.authenticateBearer("Bearer " + raw);
        assertEquals(raw, tokenService.decrypt(token));

        TriggerToken entity = tokenService.requireToken(token.getId());
        entity.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        tokenRepository.saveAndFlush(entity);
        assertEquals(403, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer " + raw)).getHttpStatus());
        entity.setExpiresAt(null);
        entity.setRevokedAt(LocalDateTime.now());
        tokenRepository.saveAndFlush(entity);
        assertEquals(403, assertThrows(ApiException.class,
                () -> tokenService.authenticateBearer("Bearer " + raw)).getHttpStatus());
    }

    @Test
    void tokenEndpointsRequireAdminAndCsrf() throws Exception {
        // 未登录调用令牌管理 401（POST 无 CSRF 先被 CSRF 拒绝 403，用 GET 验证认证）
        mockMvc.perform(get("/api/trigger-tokens/1/plaintext"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/trigger-tokens/1/snippets"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "user", roles = "USER")
    void normalUserCannotAccessTokens() throws Exception {
        mockMvc.perform(post("/api/trigger-tokens/search")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-tokens/1/plaintext"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-tokens/1/snippets"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void adminWriteWithoutCsrfRejected() throws Exception {
        mockMvc.perform(post("/api/trigger-tokens")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"no-csrf\",\"scopeType\":\"GLOBAL\"}"))
                .andExpect(status().isForbidden());
    }

    private Map<String, Object> createToken(String name, String scopeType, Long scopeId, String expiresAt)
            throws Exception {
        return createToken(name, scopeType, scopeId, expiresAt, null);
    }

    private Map<String, Object> createToken(String name, String scopeType, Long scopeId, String expiresAt,
                                            List<Long> environmentIds) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("scopeType", scopeType);
        if (scopeId != null) {
            body.put("scopeId", scopeId);
        }
        if (environmentIds != null) {
            body.put("environmentIds", environmentIds);
        }
        if (expiresAt != null) {
            body.put("expiresAt", expiresAt);
        }
        MvcResult result = mockMvc.perform(post("/api/trigger-tokens").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Map<String, Object> data = objectMapper.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) data.get("data");
        assertNotNull(payload);
        return payload;
    }

    private void expectCreateBadRequest(String json) throws Exception {
        mockMvc.perform(post("/api/trigger-tokens").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isBadRequest());
    }

    private void assertSearchTotal(String body, int expected) throws Exception {
        mockMvc.perform(post("/api/trigger-tokens/search").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(expected));
    }

    private static long idOf(Map<String, Object> view) {
        return Long.parseLong(String.valueOf(view.get("id")));
    }

    private static List<Long> longs(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(o -> Long.parseLong(String.valueOf(o))).sorted().toList();
    }

    private static List<Long> ids(List<TriggerToken> tokens) {
        return tokens.stream().map(TriggerToken::getId).sorted().toList();
    }

    private static String extractBody(String snippet) {
        int start = snippet.indexOf("  -d '");
        assertTrue(start >= 0, "snippet 应包含 -d 参数");
        String tail = snippet.substring(start + "  -d '".length());
        int end = tail.lastIndexOf('\'');
        assertTrue(end >= 0, "snippet 的 -d 参数应以单引号结束");
        return tail.substring(0, end);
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
