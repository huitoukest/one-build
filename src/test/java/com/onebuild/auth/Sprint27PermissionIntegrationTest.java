package com.onebuild.auth;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.audit.AuditLogRepository;
import com.onebuild.cleanup.BranchCleanupPolicyRepository;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.token.TriggerTokenRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sprint 2.7 三级角色、唯一超管、用户/资源归属隔离与移交集成验收。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint27/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint27/workspace-root",
        "test.context=sprint27"})
@AutoConfigureMockMvc
class Sprint27PermissionIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint27").toAbsolutePath().normalize();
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
    private AppUserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private AdminAccountInitializer adminAccountInitializer;
    @Autowired
    private OwnerService ownerService;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private EnvironmentRepository environmentRepository;
    @Autowired
    private CredentialRepository credentialRepository;
    @Autowired
    private TriggerConfigRepository configRepository;
    @Autowired
    private TriggerStepRepository stepRepository;
    @Autowired
    private BranchCleanupPolicyRepository policyRepository;
    @Autowired
    private TriggerRuleRepository ruleRepository;
    @Autowired
    private TriggerTokenRepository tokenRepository;
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private AuditLogRepository auditLogRepository;

    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        repo = makeRepo("repo-" + System.nanoTime());
    }

    @Test
    void uniqueSuperAdminSyncsFromConfigAndCannotBeManagedViaApi() throws Exception {
        AppUser admin = userRepository.findByUsername("admin").orElseThrow();
        assertEquals("SUPER_ADMIN", admin.getRole());
        assertEquals(0L, admin.getOwnerId());

        // 模拟历史脏数据：配置管理员被降级/禁用/改密，且存在第二个 SUPER_ADMIN
        admin.setRole("ADMIN");
        admin.setEnabled(false);
        admin.setPasswordHash(passwordEncoder.encode("changed-pass"));
        userRepository.saveAndFlush(admin);
        AppUser extra = new AppUser();
        extra.setUsername("legacy-super-" + System.nanoTime());
        extra.setPasswordHash(passwordEncoder.encode("extraPass123"));
        extra.setRole("SUPER_ADMIN");
        extra.setEnabled(true);
        extra.setOwnerId(0L);
        extra.setSessionVersion(0);
        extra.setCreatedAt(LocalDateTime.now());
        extra.setUpdatedAt(LocalDateTime.now());
        extra = userRepository.saveAndFlush(extra);

        adminAccountInitializer.run(null);
        AppUser synced = userRepository.findByUsername("admin").orElseThrow();
        assertEquals("SUPER_ADMIN", synced.getRole());
        assertTrue(synced.getEnabled());
        assertEquals(0L, synced.getOwnerId());
        assertTrue(passwordEncoder.matches(props.getAdmin().getPassword(), synced.getPasswordHash()));
        assertEquals("ADMIN", userRepository.findById(extra.getId()).orElseThrow().getRole());

        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");

        // 不可创建超级管理员 / 保留用户名 system
        mockMvc.perform(post("/api/users").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"super2-" + System.nanoTime()
                                + "\",\"password\":\"superPass123\",\"role\":\"SUPER_ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/users").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"system\",\"password\":\"systemPass123\",\"role\":\"USER\"}"))
                .andExpect(status().isBadRequest());
        // 不可禁用/降级/重置超管
        mockMvc.perform(put("/api/users/" + synced.getId()).with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + synced.getId() + "/role").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/users/" + synced.getId() + "/password").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"newSuperPass123\"}"))
                .andExpect(status().isForbidden());
        // 超管不可改密
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"admin123\",\"newPassword\":\"newSuperPass123\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void superAdminManagesAdminsUsersRolesAndOwnershipWhileOrdinaryAdminIsScoped() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        long adminAId = createUser(superSession, "admin-a-" + suffix, "adminAPass123", "ADMIN", null);
        long adminBId = createUser(superSession, "admin-b-" + suffix, "adminBPass123", "ADMIN", null);
        long userAId = createUser(superSession, "user-a-" + suffix, "userAPass123", "USER", null);
        long userBId = createUser(superSession, "user-b-" + suffix, "userBPass123", "USER", null);

        // 超管分配用户归属
        putJson(superSession, "/api/users/" + userAId + "/owner", "{\"ownerId\":" + adminAId + "}");
        putJson(superSession, "/api/users/" + userBId + "/owner", "{\"ownerId\":" + adminBId + "}");
        assertEquals(adminAId, userRepository.findById(userAId).orElseThrow().getOwnerId());

        // 普通管理员 A：仅见本人归属 USER
        MockHttpSession sessionA = login("admin-a-" + suffix, "adminAPass123", "ROLE_ADMIN");
        List<Map<String, Object>> listA = JsonPath.read(
                mockMvc.perform(get("/api/users").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertTrue(listA.stream().anyMatch(u -> ("user-a-" + suffix).equals(u.get("username"))));
        assertFalse(listA.stream().anyMatch(u -> ("user-b-" + suffix).equals(u.get("username"))));
        assertFalse(listA.stream().anyMatch(u -> ("admin-b-" + suffix).equals(u.get("username"))));
        assertFalse(listA.stream().anyMatch(u -> "admin".equals(u.get("username"))));

        // 普通管理员 A 创建 USER：自动归属本人；不可创建 ADMIN；不可改角色/归属
        long aliceId = createUser(sessionA, "alice-" + suffix, "alicePass123", null, null);
        AppUser alice = userRepository.findById(aliceId).orElseThrow();
        assertEquals("USER", alice.getRole());
        assertEquals(adminAId, alice.getOwnerId());
        mockMvc.perform(post("/api/users").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"evil-admin-" + suffix + "\",\"password\":\"evilPass123\","
                                + "\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + aliceId + "/role").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + aliceId + "/owner").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ownerId\":0}"))
                .andExpect(status().isForbidden());
        // 不可操作他人归属用户
        mockMvc.perform(put("/api/users/" + userBId + "/password").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"hackedPass123\"}"))
                .andExpect(status().isForbidden());
        // 本人归属用户可重置密码
        putJson(sessionA, "/api/users/" + aliceId + "/password", "{\"newPassword\":\"aliceReset123\"}");
        assertTrue(passwordEncoder.matches("aliceReset123",
                userRepository.findById(aliceId).orElseThrow().getPasswordHash()));

        // 超管移交 alice 归属到 B：A 不可见，B 可见
        putJson(superSession, "/api/users/" + aliceId + "/owner", "{\"ownerId\":" + adminBId + "}");
        List<Map<String, Object>> listAAfter = JsonPath.read(
                mockMvc.perform(get("/api/users").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertFalse(listAAfter.stream().anyMatch(u -> ("alice-" + suffix).equals(u.get("username"))));
        MockHttpSession sessionB = login("admin-b-" + suffix, "adminBPass123", "ROLE_ADMIN");
        List<Map<String, Object>> listB = JsonPath.read(
                mockMvc.perform(get("/api/users").session(sessionB))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertTrue(listB.stream().anyMatch(u -> ("alice-" + suffix).equals(u.get("username"))));

        // 超管调整角色 USER→ADMIN，再降回 USER
        putJson(superSession, "/api/users/" + userAId + "/role", "{\"role\":\"ADMIN\"}");
        AppUser promoted = userRepository.findById(userAId).orElseThrow();
        assertEquals("ADMIN", promoted.getRole());
        assertEquals(0L, promoted.getOwnerId());
        putJson(superSession, "/api/users/" + userAId + "/role", "{\"role\":\"USER\"}");

        // 审计：创建/移交/角色变更
        List<Map<String, Object>> audits = JsonPath.read(
                mockMvc.perform(get("/api/audit-logs").param("size", "100").session(superSession))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(audits.stream().anyMatch(a -> "CREATE".equals(a.get("action"))
                && "USER".equals(a.get("targetType"))
                && String.valueOf(aliceId).equals(String.valueOf(a.get("targetId")))));
        assertTrue(audits.stream().anyMatch(a -> "UPDATE".equals(a.get("action"))
                && String.valueOf(aliceId).equals(String.valueOf(a.get("targetId")))
                && String.valueOf(a.get("detail")).contains("移交用户")));
        assertTrue(audits.stream().anyMatch(a -> "UPDATE".equals(a.get("action"))
                && String.valueOf(userAId).equals(String.valueOf(a.get("targetId")))
                && String.valueOf(a.get("detail")).contains("角色")));
    }

    @Test
    void resourceOwnershipIsolationAndProjectTransferCascade() throws Exception {
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        String suffix = String.valueOf(System.nanoTime());
        long adminAId = createUser(superSession, "res-a-" + suffix, "resAPass123", "ADMIN", null);
        long adminBId = createUser(superSession, "res-b-" + suffix, "resBPass123", "ADMIN", null);
        MockHttpSession sessionA = login("res-a-" + suffix, "resAPass123", "ROLE_ADMIN");
        MockHttpSession sessionB = login("res-b-" + suffix, "resBPass123", "ROLE_ADMIN");

        long credA = id(postJson(sessionA, "/api/credentials",
                "{\"name\":\"cred-a-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\","
                        + "\"secret\":\"secret-cred-a\"}"));
        assertEquals(adminAId, credentialRepository.findById(credA).orElseThrow().getOwnerId());

        long envA = id(postJson(sessionA, "/api/environments",
                "{\"name\":\"env-a-" + suffix + "\",\"envKey\":\"env_a_" + suffix + "\",\"env\":{\"K\":\"V\"}}"));
        assertEquals(adminAId, environmentRepository.findById(envA).orElseThrow().getOwnerId());

        long projectA = id(postJson(sessionA, "/api/projects",
                "{\"name\":\"proj-a-" + suffix + "\",\"repoUrl\":\""
                        + escape(repo.toString()) + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\","
                        + "\"credentialId\":" + credA + "}"));
        assertEquals(adminAId, projectRepository.findById(projectA).orElseThrow().getOwnerId());

        long configA = id(postJson(sessionA, "/api/trigger-configs",
                "{\"projectId\":" + projectA + ",\"environmentId\":" + envA
                        + ",\"overallTimeoutSeconds\":120,\"enabled\":true}"));
        assertEquals(adminAId, configRepository.findById(configA).orElseThrow().getOwnerId());

        MvcResult stepResult = mockMvc.perform(post("/api/trigger-configs/" + configA + "/steps")
                        .with(csrf()).session(sessionA).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"step-a\",\"stepCategory\":3,\"sortValue\":10,"
                                + "\"mode\":\"SCRIPT\",\"command\":\"echo A\",\"shell\":\"auto\",\"workdir\":\".\"}"))
                .andExpect(status().isOk()).andReturn();
        assertEquals(adminAId, ((Number) JsonPath.read(
                stepResult.getResponse().getContentAsString(), "$.data.ownerId")).longValue());
        long stepId = ((Number) JsonPath.read(
                stepResult.getResponse().getContentAsString(), "$.data.id")).longValue();
        assertEquals(adminAId, stepRepository.findById(stepId).orElseThrow().getOwnerId());
        List<Map<String, Object>> stepsA = JsonPath.read(
                mockMvc.perform(get("/api/trigger-configs/" + configA + "/steps").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertTrue(stepsA.size() >= 4);
        assertTrue(stepsA.stream().allMatch(s -> ((Number) s.get("ownerId")).longValue() == adminAId),
                "内置与用户步骤均应归属配置/项目归属管理员");
        mockMvc.perform(get("/api/trigger-configs/" + configA + "/steps").session(sessionB))
                .andExpect(status().isForbidden());

        putJson(sessionA, "/api/projects/" + projectA + "/cleanup-policy",
                "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                        + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":10}");
        assertEquals(adminAId, policyRepository.findByProjectId(projectA).orElseThrow().getOwnerId());

        String ruleResp = postJson(sessionA, "/api/trigger-rules",
                "{\"name\":\"rule-a-" + suffix + "\",\"environmentId\":" + envA
                        + ",\"projectId\":" + projectA + ",\"eventType\":\"PUSH\",\"branchFilter\":\"main\","
                        + "\"enabled\":true}").getResponse().getContentAsString(StandardCharsets.UTF_8);
        long ruleA = Long.parseLong((String) JsonPath.read(ruleResp, "$.data.id"));
        assertEquals(adminAId, ruleRepository.findById(ruleA).orElseThrow().getOwnerId());

        String tokenResp = postJson(sessionA, "/api/trigger-tokens",
                "{\"name\":\"tok-a-" + suffix + "\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectA
                        + "}").getResponse().getContentAsString(StandardCharsets.UTF_8);
        long tokenA = Long.parseLong((String) JsonPath.read(tokenResp, "$.data.id"));

        // 普通管理员 B 看不到 A 的资源，也不能越权引用/查看
        mockMvc.perform(get("/api/projects/" + projectA).session(sessionB))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA + "/deployment-context").session(sessionB))
                .andExpect(status().isForbidden());
        List<Map<String, Object>> projectsB = JsonPath.read(
                mockMvc.perform(get("/api/projects").session(sessionB))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertFalse(projectsB.stream().anyMatch(p -> ("proj-a-" + suffix).equals(p.get("name"))));
        List<Map<String, Object>> credsB = JsonPath.read(
                mockMvc.perform(get("/api/credentials").session(sessionB))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertFalse(credsB.stream().anyMatch(c -> ("cred-a-" + suffix).equals(c.get("name"))));
        List<Map<String, Object>> envsB = JsonPath.read(
                mockMvc.perform(get("/api/environments").session(sessionB))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertFalse(envsB.stream().anyMatch(e -> ("env-a-" + suffix).equals(e.get("name"))));
        List<Map<String, Object>> rulesB = JsonPath.read(
                mockMvc.perform(get("/api/trigger-rules").session(sessionB))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertFalse(rulesB.stream().anyMatch(r -> ("rule-a-" + suffix).equals(r.get("name"))));
        List<Map<String, Object>> tokensB = JsonPath.read(
                mockMvc.perform(post("/api/trigger-tokens/search").with(csrf()).session(sessionB)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"size\":100}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertFalse(tokensB.stream().anyMatch(t -> ("tok-a-" + suffix).equals(t.get("name"))));

        // B 不能绑定 A 的项目/环境/凭证，不能创建全局令牌
        mockMvc.perform(post("/api/trigger-configs").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + projectA + ",\"environmentId\":" + envA + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-rules").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-rule\",\"environmentId\":" + envA
                                + ",\"projectId\":" + projectA + ",\"eventType\":\"PUSH\","
                                + "\"branchFilter\":\"main\",\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-proj-token\",\"scopeType\":\"PROJECT\",\"scopeId\":"
                                + projectA + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-global-token\",\"scopeType\":\"GLOBAL\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/validate").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + escape(repo.toString()) + "\",\"repoType\":\"FILE_PATH\","
                                + "\"credentialId\":" + credA + "}"))
                .andExpect(status().isForbidden());

        // 普通管理员不可调用超管专属移交接口
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"PROJECT\",\"resourceId\":" + projectA
                                + ",\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isForbidden());

        // 超管全量可见
        List<Map<String, Object>> projectsSuper = JsonPath.read(
                mockMvc.perform(get("/api/projects").param("size", "100").session(superSession))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(projectsSuper.stream().anyMatch(p -> ("proj-a-" + suffix).equals(p.get("name"))));

        // 超管移交项目给 B：级联配置/步骤/清理策略/绑定规则 + 归属源管理员的凭证/环境一并过户
        Map<String, Object> transferResult = JsonPath.read(
                mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"resourceType\":\"PROJECT\",\"resourceId\":" + projectA
                                        + ",\"ownerId\":" + adminBId + "}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertEquals(adminBId, ((Number) transferResult.get("ownerId")).longValue());
        assertEquals(adminBId, projectRepository.findById(projectA).orElseThrow().getOwnerId());
        assertEquals(adminBId, credentialRepository.findById(credA).orElseThrow().getOwnerId());
        assertEquals(adminBId, environmentRepository.findById(envA).orElseThrow().getOwnerId());
        assertEquals(adminBId, configRepository.findById(configA).orElseThrow().getOwnerId());
        assertEquals(adminBId, stepRepository.findById(stepId).orElseThrow().getOwnerId());
        assertEquals(adminBId, policyRepository.findByProjectId(projectA).orElseThrow().getOwnerId());
        assertEquals(adminBId, ruleRepository.findById(ruleA).orElseThrow().getOwnerId());

        mockMvc.perform(get("/api/projects/" + projectA).session(sessionB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerId").value(adminBId));
        mockMvc.perform(get("/api/projects/" + projectA).session(sessionA))
                .andExpect(status().isForbidden());

        // 项目令牌限定环境必须归属本人项目/环境范围：B 的项目令牌不能限定 A 的环境
        long envA2 = id(postJson(sessionA, "/api/environments",
                "{\"name\":\"env-a2-" + suffix + "\",\"envKey\":\"env_a2_" + suffix + "\",\"env\":{\"K\":\"V2\"}}"));
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"tok-b-limited-" + suffix + "\",\"scopeType\":\"PROJECT\","
                                + "\"scopeId\":" + projectA + ",\"environmentIds\":[" + envA2 + "]}"))
                .andExpect(status().isForbidden());

        // 凭证/环境跨归属引用时拒绝移交（新建 A 的凭证与项目引用）
        long credA2 = id(postJson(sessionA, "/api/credentials",
                "{\"name\":\"cred-a2-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\","
                        + "\"secret\":\"secret-cred-a2\"}"));
        Path repo2 = makeRepo("repo2-" + System.nanoTime());
        long projectA2 = id(postJson(sessionA, "/api/projects",
                "{\"name\":\"proj-a2-" + suffix + "\",\"repoUrl\":\""
                        + escape(repo2.toString()) + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\","
                        + "\"credentialId\":" + credA2 + "}"));
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"CREDENTIAL\",\"resourceId\":" + credA2
                                + ",\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isConflict());
        // 移交到 0（超管/系统）同样不得留下普通管理员项目引用系统凭证
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"CREDENTIAL\",\"resourceId\":" + credA2
                                + ",\"ownerId\":0}"))
                .andExpect(status().isConflict());
        assertEquals(adminAId, credentialRepository.findById(credA2).orElseThrow().getOwnerId());
        assertEquals(adminAId, projectRepository.findById(projectA2).orElseThrow().getOwnerId());

        // 单独移交绑定他人项目/环境的触发规则被拒绝
        String ruleA2Resp = postJson(sessionA, "/api/trigger-rules",
                "{\"name\":\"rule-a2-" + suffix + "\",\"environmentId\":" + envA2
                        + ",\"projectId\":" + projectA2 + ",\"eventType\":\"PUSH\",\"branchFilter\":\"main\","
                        + "\"enabled\":true}").getResponse().getContentAsString(StandardCharsets.UTF_8);
        long ruleA2 = Long.parseLong((String) JsonPath.read(ruleA2Resp, "$.data.id"));
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"TRIGGER_RULE\",\"resourceId\":" + ruleA2
                                + ",\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isConflict());
        assertEquals(adminAId, ruleRepository.findById(ruleA2).orElseThrow().getOwnerId());

        // 任务归属隔离：B 不可查看/取消 A 项目的任务
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(projectA2);
        task.setStatus("SUCCESS");
        task.setCreatedAt(LocalDateTime.now());
        task.setFinishedAt(LocalDateTime.now());
        task.setCreatedByName("res-a-" + suffix);
        task = taskRepository.saveAndFlush(task);
        mockMvc.perform(get("/api/tasks/" + task.getId()).session(sessionB))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + task.getId() + "/logs").session(sessionB))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + task.getId()).session(sessionA))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/tasks/" + task.getId() + "/logs").session(sessionA))
                .andExpect(status().isOk());

        // 审计含 TRANSFER 记录
        List<Map<String, Object>> audits = JsonPath.read(
                mockMvc.perform(get("/api/audit-logs").param("size", "100").session(superSession))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(audits.stream().anyMatch(a -> "TRANSFER".equals(a.get("action"))
                && "PROJECT".equals(a.get("targetType"))
                && String.valueOf(projectA).equals(String.valueOf(a.get("targetId")))));
    }

    @Test
    void unboundRulesAndScopedTokensFollowOwnership() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        MockHttpSession superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        long adminAId = createUser(superSession, "cl-a-" + suffix, "adminAPass123", "ADMIN", null);
        long adminBId = createUser(superSession, "cl-b-" + suffix, "adminBPass123", "ADMIN", null);
        MockHttpSession sessionA = login("cl-a-" + suffix, "adminAPass123", "ROLE_ADMIN");
        MockHttpSession sessionB = login("cl-b-" + suffix, "adminBPass123", "ROLE_ADMIN");

        long envA = id(postJson(sessionA, "/api/environments",
                "{\"name\":\"cl-env-a-" + suffix + "\",\"envKey\":\"cl_env_a_" + suffix + "\"}"));
        long projectA = id(postJson(sessionA, "/api/projects",
                "{\"name\":\"cl-proj-a-" + suffix + "\",\"repoUrl\":\""
                        + escape(makeRepo("cl-repo-" + suffix).toString())
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"}"));

        // P1-1：普通管理员不可创建未绑定项目规则；超管/系统未绑定规则允许
        mockMvc.perform(post("/api/trigger-rules").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"cl-unbound-" + suffix + "\",\"environmentId\":" + envA
                                + ",\"sourceBranches\":[\"feature/*\"],\"eventType\":\"PUSH\","
                                + "\"branchFilter\":\"feature/*\",\"enabled\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("普通管理员创建的触发规则必须绑定归属本人的项目"));
        long envSys = id(postJson(superSession, "/api/environments",
                "{\"name\":\"cl-env-sys-" + suffix + "\",\"envKey\":\"cl_env_sys_" + suffix + "\"}"));
        String unboundRuleJson = postJson(superSession, "/api/trigger-rules",
                "{\"name\":\"cl-sys-unbound-" + suffix + "\",\"environmentId\":" + envSys
                        + ",\"sourceBranches\":[\"feature/*\"],\"eventType\":\"PUSH\","
                        + "\"branchFilter\":\"feature/*\",\"enabled\":true}")
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        long unboundRule = Long.parseLong(JsonPath.<String>read(unboundRuleJson, "$.data.id"));
        assertEquals(0L, ruleRepository.findById(unboundRule).orElseThrow().getOwnerId());

        // 项目与环境作用域令牌（配置关联环境，确保环境随项目级联移交）
        id(postJson(sessionA, "/api/trigger-configs",
                "{\"projectId\":" + projectA + ",\"environmentId\":" + envA + ",\"enabled\":true}"));
        long projectToken = snowflakeId(postJson(sessionA, "/api/trigger-tokens",
                "{\"name\":\"cl-tok-p-" + suffix + "\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectA + "}"));
        long envToken = snowflakeId(postJson(sessionA, "/api/trigger-tokens",
                "{\"name\":\"cl-tok-e-" + suffix + "\",\"scopeType\":\"ENVIRONMENT\",\"scopeId\":" + envA + "}"));
        assertEquals(adminAId, tokenRepository.findById(projectToken).orElseThrow().getOwnerId());

        // P1-2：项目移交至 B，项目与随项目级联环境的令牌归属同步到 B
        putJson(superSession, "/api/ownership/transfer",
                "{\"resourceType\":\"PROJECT\",\"resourceId\":" + projectA + ",\"ownerId\":" + adminBId + "}");
        assertEquals(adminBId, tokenRepository.findById(projectToken).orElseThrow().getOwnerId());
        assertEquals(adminBId, tokenRepository.findById(envToken).orElseThrow().getOwnerId());
        assertEquals(adminBId, environmentRepository.findById(envA).orElseThrow().getOwnerId());
        List<Map<String, Object>> audits = JsonPath.read(
                mockMvc.perform(get("/api/audit-logs").param("size", "100").session(superSession))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(audits.stream().anyMatch(a -> "TRANSFER".equals(a.get("action"))
                && "TRIGGER_TOKEN".equals(a.get("targetType"))
                && String.valueOf(projectToken).equals(String.valueOf(a.get("targetId")))));

        // P1-2：单独移交项目/环境令牌时目标归属必须与作用域资源一致
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"TRIGGER_TOKEN\",\"resourceId\":" + projectToken
                                + ",\"ownerId\":" + adminAId + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
        assertEquals(adminBId, tokenRepository.findById(projectToken).orElseThrow().getOwnerId());
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"TRIGGER_TOKEN\",\"resourceId\":" + projectToken
                                + ",\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isOk());
        assertTrue(sessionB != null && adminAId != adminBId);
    }

    private long createUser(MockHttpSession session, String username, String password,
                            String role, Long ownerId) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\""
                + (role == null ? "" : ",\"role\":\"" + role + "\"")
                + (ownerId == null ? "" : ",\"ownerId\":" + ownerId) + "}";
        return id(postJson(session, "/api/users", body));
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

    private long snowflakeId(MvcResult result) throws Exception {
        return Long.parseLong(JsonPath.<String>read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id"));
    }

    private long id(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id")).longValue();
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

    private static String escape(String value) {
        return value.replace("\\", "\\\\");
    }
}
