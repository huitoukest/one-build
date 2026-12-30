package com.onebuild.auth;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.7 严格操作边界测试：SUPER_ADMIN / ADMIN / USER 对数据与接口的读/写/引用/移交边界。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint27-boundary/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint27-boundary/workspace-root",
        "test.context=sprint27-boundary"})
@AutoConfigureMockMvc
class Sprint27PermissionBoundaryTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint27-boundary").toAbsolutePath().normalize();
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
    private ProjectRepository projectRepository;
    @Autowired
    private MergeTaskRepository taskRepository;

    private String suffix;
    private MockHttpSession superSession;
    private MockHttpSession sessionA;
    private MockHttpSession sessionB;
    private MockHttpSession userSession;
    private long adminAId;
    private long adminBId;
    private long userId;
    private String adminAUsername;
    private String adminBUsername;
    private String userUsername;

    @BeforeEach
    void setUp() throws Exception {
        suffix = String.valueOf(System.nanoTime());
        superSession = login("admin", props.getAdmin().getPassword(), "ROLE_SUPER_ADMIN");
        adminAUsername = "bd-a-" + suffix;
        adminBUsername = "bd-b-" + suffix;
        userUsername = "bd-u-" + suffix;
        adminAId = createUser(superSession, adminAUsername, "adminAPass123", "ADMIN", null);
        adminBId = createUser(superSession, adminBUsername, "adminBPass123", "ADMIN", null);
        userId = createUser(superSession, userUsername, "userPass123", "USER", "0");
        sessionA = login(adminAUsername, "adminAPass123", "ROLE_ADMIN");
        sessionB = login(adminBUsername, "adminBPass123", "ROLE_ADMIN");
        userSession = login(userUsername, "userPass123", "ROLE_USER");
    }

    @Test
    void projectEnvironmentCredentialBoundaries() throws Exception {
        Path repoSuper = makeRepo("super-" + suffix);
        Path repoA = makeRepo("a-" + suffix);
        Path repoB = makeRepo("b-" + suffix);

        long credSuper = id(postJson(superSession, "/api/credentials",
                "{\"name\":\"bd-cred-super-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\","
                        + "\"secret\":\"secret-super\"}"));
        long envSuper = id(postJson(superSession, "/api/environments",
                "{\"name\":\"bd-env-super-" + suffix + "\",\"envKey\":\"bd_env_s_" + suffix + "\"}"));
        long projectSuper = id(postJson(superSession, "/api/projects",
                "{\"name\":\"bd-proj-super-" + suffix + "\",\"repoUrl\":\"" + esc(repoSuper)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"}"));

        long credA = id(postJson(sessionA, "/api/credentials",
                "{\"name\":\"bd-cred-a-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\","
                        + "\"secret\":\"secret-a\"}"));
        long envA = id(postJson(sessionA, "/api/environments",
                "{\"name\":\"bd-env-a-" + suffix + "\",\"envKey\":\"bd_env_a_" + suffix + "\"}"));
        long projectA = id(postJson(sessionA, "/api/projects",
                "{\"name\":\"bd-proj-a-" + suffix + "\",\"repoUrl\":\"" + esc(repoA)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\",\"credentialId\":" + credA + "}"));

        long credB = id(postJson(sessionB, "/api/credentials",
                "{\"name\":\"bd-cred-b-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\","
                        + "\"secret\":\"secret-b\"}"));
        long envB = id(postJson(sessionB, "/api/environments",
                "{\"name\":\"bd-env-b-" + suffix + "\",\"envKey\":\"bd_env_b_" + suffix + "\"}"));
        long projectB = id(postJson(sessionB, "/api/projects",
                "{\"name\":\"bd-proj-b-" + suffix + "\",\"repoUrl\":\"" + esc(repoB)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\",\"credentialId\":" + credB + "}"));

        // 列表边界
        assertTrue(projectNames(superSession).containsAll(List.of("bd-proj-super-" + suffix,
                "bd-proj-a-" + suffix, "bd-proj-b-" + suffix)));
        Set<String> projectsA = projectNames(sessionA);
        assertTrue(projectsA.contains("bd-proj-a-" + suffix));
        assertFalse(projectsA.contains("bd-proj-b-" + suffix));
        assertFalse(projectsA.contains("bd-proj-super-" + suffix));
        Set<String> projectsB = projectNames(sessionB);
        assertTrue(projectsB.contains("bd-proj-b-" + suffix));
        assertFalse(projectsB.contains("bd-proj-a-" + suffix));
        assertFalse(projectsB.contains("bd-proj-super-" + suffix));
        assertTrue(projectNames(userSession).containsAll(List.of("bd-proj-super-" + suffix,
                "bd-proj-a-" + suffix, "bd-proj-b-" + suffix)));

        assertTrue(credentialNames(superSession).containsAll(List.of("bd-cred-super-" + suffix,
                "bd-cred-a-" + suffix, "bd-cred-b-" + suffix)));
        assertTrue(credentialNames(sessionA).contains("bd-cred-a-" + suffix));
        assertFalse(credentialNames(sessionA).contains("bd-cred-b-" + suffix));
        assertFalse(credentialNames(sessionA).contains("bd-cred-super-" + suffix));
        assertFalse(credentialNames(sessionB).contains("bd-cred-a-" + suffix));
        mockMvc.perform(get("/api/credentials").session(userSession)).andExpect(status().isForbidden());

        assertTrue(environmentNames(superSession).containsAll(List.of("bd-env-super-" + suffix,
                "bd-env-a-" + suffix, "bd-env-b-" + suffix)));
        assertTrue(environmentNames(sessionA).contains("bd-env-a-" + suffix));
        assertFalse(environmentNames(sessionA).contains("bd-env-b-" + suffix));
        assertFalse(environmentNames(sessionA).contains("bd-env-super-" + suffix));
        assertFalse(environmentNames(sessionB).contains("bd-env-a-" + suffix));
        mockMvc.perform(get("/api/environments").session(userSession)).andExpect(status().isForbidden());

        // 详情/写边界
        mockMvc.perform(get("/api/projects/" + projectB).session(sessionA)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectSuper).session(sessionA)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA).session(sessionB)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectSuper).session(sessionB)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA).session(userSession)).andExpect(status().isOk());
        mockMvc.perform(get("/api/projects/" + projectSuper).session(userSession)).andExpect(status().isOk());

        mockMvc.perform(put("/api/projects/" + projectB + "/enabled").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + projectSuper + "/enabled").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + projectA + "/enabled").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/projects/" + projectA + "/enabled").with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + projectB + "/enabled").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/projects/" + projectB).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/credentials/" + credB).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/environments/" + envB).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/credentials/" + credB).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-cred-b-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/environments/" + envB).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-env-b-" + suffix + "\",\"envKey\":\"bd_env_b_" + suffix + "\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/credentials/" + credB).with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-cred-b-" + suffix + "\",\"authType\":\"TOKEN\",\"username\":\"it\"}"))
                .andExpect(status().isForbidden());

        // 跨归属引用边界：普通管理员不能引用他人/系统凭证或环境
        mockMvc.perform(post("/api/projects/validate").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + esc(repoA) + "\",\"repoType\":\"FILE_PATH\","
                                + "\"credentialId\":" + credB + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/validate").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + esc(repoA) + "\",\"repoType\":\"FILE_PATH\","
                                + "\"credentialId\":" + credSuper + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/environments").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-env-ref-" + suffix + "\",\"envKey\":\"bd_env_ref_" + suffix
                                + "\",\"targetCredentialId\":" + credB + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/environments").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-env-ref2-" + suffix + "\",\"envKey\":\"bd_env_ref2_" + suffix
                                + "\",\"targetCredentialId\":" + credSuper + "}"))
                .andExpect(status().isForbidden());
        Path repoRef = makeRepo("ref-" + suffix);
        mockMvc.perform(post("/api/projects").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bd-proj-ref-" + suffix + "\",\"repoUrl\":\"" + esc(repoRef)
                                + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\","
                                + "\"credentialId\":" + credB + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA + "/deployment-context").session(sessionB))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA + "/branches").session(sessionB))
                .andExpect(status().isForbidden());
    }

    @Test
    void configRuleTokenAndCleanupBoundaries() throws Exception {
        Path repoA = makeRepo("cfg-a-" + suffix);
        Path repoB = makeRepo("cfg-b-" + suffix);
        long envA = id(postJson(sessionA, "/api/environments",
                "{\"name\":\"bd-env-cfg-a-" + suffix + "\",\"envKey\":\"bd_env_cfg_a_" + suffix + "\"}"));
        long envB = id(postJson(sessionB, "/api/environments",
                "{\"name\":\"bd-env-cfg-b-" + suffix + "\",\"envKey\":\"bd_env_cfg_b_" + suffix + "\"}"));
        long projectA = id(postJson(sessionA, "/api/projects",
                "{\"name\":\"bd-proj-cfg-a-" + suffix + "\",\"repoUrl\":\"" + esc(repoA)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"}"));
        long projectB = id(postJson(sessionB, "/api/projects",
                "{\"name\":\"bd-proj-cfg-b-" + suffix + "\",\"repoUrl\":\"" + esc(repoB)
                        + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\"}"));
        long configA = id(postJson(sessionA, "/api/trigger-configs",
                "{\"projectId\":" + projectA + ",\"environmentId\":" + envA + ",\"enabled\":true}"));
        long configB = id(postJson(sessionB, "/api/trigger-configs",
                "{\"projectId\":" + projectB + ",\"environmentId\":" + envB + ",\"enabled\":true}"));
        postJson(sessionA, "/api/trigger-configs/" + configA + "/steps",
                "{\"name\":\"step-a\",\"stepCategory\":3,\"sortValue\":10,\"mode\":\"SCRIPT\","
                        + "\"command\":\"echo A\",\"shell\":\"auto\",\"workdir\":\".\"}");
        postJson(sessionB, "/api/trigger-configs/" + configB + "/steps",
                "{\"name\":\"step-b\",\"stepCategory\":3,\"sortValue\":10,\"mode\":\"SCRIPT\","
                        + "\"command\":\"echo B\",\"shell\":\"auto\",\"workdir\":\".\"}");
        String ruleAId = (String) JsonPath.read(postJson(sessionA, "/api/trigger-rules",
                "{\"name\":\"bd-rule-a-" + suffix + "\",\"environmentId\":" + envA
                        + ",\"projectId\":" + projectA + ",\"eventType\":\"PUSH\",\"branchFilter\":\"main\","
                        + "\"enabled\":true}").getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id");
        String ruleBId = (String) JsonPath.read(postJson(sessionB, "/api/trigger-rules",
                "{\"name\":\"bd-rule-b-" + suffix + "\",\"environmentId\":" + envB
                        + ",\"projectId\":" + projectB + ",\"eventType\":\"PUSH\",\"branchFilter\":\"main\","
                        + "\"enabled\":true}").getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.id");
        String tokenAId = (String) JsonPath.read(postJson(sessionA, "/api/trigger-tokens",
                "{\"name\":\"bd-tok-a-" + suffix + "\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectA + "}")
                .getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        String tokenBId = (String) JsonPath.read(postJson(sessionB, "/api/trigger-tokens",
                "{\"name\":\"bd-tok-b-" + suffix + "\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectB + "}")
                .getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        postJson(superSession, "/api/trigger-tokens",
                "{\"name\":\"bd-tok-global-" + suffix + "\",\"scopeType\":\"GLOBAL\"}");
        putJson(sessionA, "/api/projects/" + projectA + "/cleanup-policy",
                "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                        + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":10}");
        putJson(sessionB, "/api/projects/" + projectB + "/cleanup-policy",
                "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                        + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":10}");

        // 触发配置/步骤边界
        mockMvc.perform(get("/api/trigger-configs").param("projectId", String.valueOf(projectB))
                        .param("environmentId", String.valueOf(envB)).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-configs").param("projectId", String.valueOf(projectB))
                        .param("environmentId", String.valueOf(envB)).session(superSession))
                .andExpect(status().isOk());
        List<Map<String, Object>> configsA = JsonPath.read(
                mockMvc.perform(get("/api/trigger-configs/list").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertTrue(configsA.stream().anyMatch(c -> ((Number) c.get("projectId")).longValue() == projectA));
        assertFalse(configsA.stream().anyMatch(c -> ((Number) c.get("projectId")).longValue() == projectB));
        assertTrue(JsonPath.<List<Map<String, Object>>>read(
                mockMvc.perform(get("/api/trigger-configs/list").session(superSession))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data").stream().anyMatch(c -> ((Number) c.get("projectId")).longValue() == projectB));

        mockMvc.perform(get("/api/trigger-configs/" + configB + "/steps").session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-configs/" + configB + "/steps").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil\",\"stepCategory\":3,\"sortValue\":1,\"mode\":\"SCRIPT\","
                                + "\"command\":\"echo evil\",\"shell\":\"auto\",\"workdir\":\".\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/trigger-configs/" + configB + "/steps/0").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sortValue\":15}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-configs/" + configB + "/steps/0/test").with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-configs/" + configB + "/copy").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"targetEnvironmentId\":" + envA + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-configs/" + configA + "/steps").session(userSession))
                .andExpect(status().isForbidden());

        // 触发规则边界
        List<Map<String, Object>> rulesA = JsonPath.read(
                mockMvc.perform(get("/api/trigger-rules").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(rulesA.stream().anyMatch(r -> ("bd-rule-a-" + suffix).equals(r.get("name"))));
        assertFalse(rulesA.stream().anyMatch(r -> ("bd-rule-b-" + suffix).equals(r.get("name"))));
        mockMvc.perform(put("/api/trigger-rules/" + ruleBId).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil\",\"environmentId\":" + envB + ",\"projectId\":" + projectB
                                + ",\"eventType\":\"PUSH\",\"branchFilter\":\"main\",\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-rules/" + ruleBId + "/run").with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/trigger-rules/" + ruleBId).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-rules").session(userSession)).andExpect(status().isForbidden());

        // 令牌边界
        List<Map<String, Object>> tokensA = JsonPath.read(
                mockMvc.perform(post("/api/trigger-tokens/search").with(csrf()).session(sessionA)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"size\":100}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        assertTrue(tokensA.stream().anyMatch(t -> ("bd-tok-a-" + suffix).equals(t.get("name"))));
        assertFalse(tokensA.stream().anyMatch(t -> ("bd-tok-b-" + suffix).equals(t.get("name"))));
        assertFalse(tokensA.stream().anyMatch(t -> ("bd-tok-global-" + suffix).equals(t.get("name"))));
        mockMvc.perform(get("/api/trigger-tokens/" + tokenBId + "/plaintext").session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-tokens/" + tokenBId + "/snippets").session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens/" + tokenBId + "/revoke").with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/trigger-tokens/" + tokenBId).with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-global\",\"scopeType\":\"GLOBAL\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-proj\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectB + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-env\",\"scopeType\":\"ENVIRONMENT\",\"scopeId\":" + envB + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil-lim\",\"scopeType\":\"PROJECT\",\"scopeId\":" + projectA
                                + ",\"environmentIds\":[" + envB + "]}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-tokens/search").with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        assertTrue(JsonPath.<List<Map<String, Object>>>read(
                mockMvc.perform(post("/api/trigger-tokens/search").with(csrf()).session(superSession)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"size\":100}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items").stream().map(t -> t.get("name"))
                .collect(Collectors.toSet()).containsAll(List.of("bd-tok-a-" + suffix,
                        "bd-tok-b-" + suffix, "bd-tok-global-" + suffix)));

        // 清理策略边界
        mockMvc.perform(get("/api/projects/" + projectB + "/cleanup-policy").session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + projectB + "/cleanup-policy").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/" + projectB + "/cleanup/run").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"dryRun\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/" + projectA + "/cleanup-policy").session(sessionA))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/projects/" + projectA + "/cleanup-policy").session(userSession))
                .andExpect(status().isForbidden());
    }

    @Test
    void taskAndAuditBoundaries() throws Exception {
        String projectAName = "bd-task-proj-a-" + suffix;
        String projectBName = "bd-task-proj-b-" + suffix;
        Project projectA = saveProject(projectAName, adminAId);
        Project projectB = saveProject(projectBName, adminBId);

        MergeTask taskA = saveTask(projectA.getId(), adminAUsername, "SUCCESS", true);
        MergeTask taskB = saveTask(projectB.getId(), adminBUsername, "SUCCESS", true);
        MergeTask taskUser = saveTask(projectA.getId(), userUsername, "PENDING", false);
        MergeTask taskACancel = saveTask(projectA.getId(), adminAUsername, "PENDING", false);
        MergeTask taskBCancel = saveTask(projectB.getId(), adminBUsername, "PENDING", false);
        MergeTask taskAForce = saveTask(projectA.getId(), adminAUsername, "PENDING", false);

        // 列表过滤
        Set<Long> listA = taskProjectIds(sessionA);
        assertTrue(listA.contains(projectA.getId()));
        assertFalse(listA.contains(projectB.getId()));
        Set<Long> listB = taskProjectIds(sessionB);
        assertTrue(listB.contains(projectB.getId()));
        assertFalse(listB.contains(projectA.getId()));
        assertTrue(taskProjectIds(superSession).containsAll(List.of(projectA.getId(), projectB.getId())));
        assertTrue(taskProjectIds(userSession).containsAll(List.of(projectA.getId(), projectB.getId())));

        // 详情与日志边界
        mockMvc.perform(get("/api/tasks/" + taskB.getId()).session(sessionA)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + taskB.getId() + "/logs").session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + taskA.getId()).session(sessionB)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/tasks/" + taskA.getId()).session(userSession)).andExpect(status().isOk());
        mockMvc.perform(get("/api/tasks/" + taskA.getId() + "/logs").session(userSession)).andExpect(status().isOk());
        mockMvc.perform(get("/api/tasks/" + taskA.getId()).session(superSession)).andExpect(status().isOk());

        // 取消边界
        mockMvc.perform(post("/api/tasks/" + taskACancel.getId() + "/cancel").with(csrf()).session(userSession))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/" + taskBCancel.getId() + "/cancel").with(csrf()).session(sessionA))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/" + taskUser.getId() + "/cancel").with(csrf()).session(userSession))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/tasks/" + taskACancel.getId() + "/cancel").with(csrf()).session(sessionA))
                .andExpect(status().isOk());

        // 强制取消边界
        mockMvc.perform(post("/api/tasks/" + taskBCancel.getId() + "/force-cancel").with(csrf())
                        .session(userSession).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/" + taskBCancel.getId() + "/force-cancel").with(csrf())
                        .session(sessionA).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/" + taskAForce.getId() + "/force-cancel").with(csrf())
                        .session(sessionA).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"own\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/tasks/" + taskBCancel.getId() + "/force-cancel").with(csrf())
                        .session(superSession).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"super\"}"))
                .andExpect(status().isOk());

        // 审计日志边界
        mockMvc.perform(get("/api/audit-logs").session(superSession)).andExpect(status().isOk());
        mockMvc.perform(get("/api/audit-logs").session(sessionA)).andExpect(status().isOk());
        mockMvc.perform(get("/api/audit-logs").session(userSession)).andExpect(status().isForbidden());
    }

    @Test
    void userManagementBoundaries() throws Exception {
        long ownUser = createUser(superSession, "bd-own-" + suffix, "ownPass123", "USER",
                String.valueOf(adminAId));
        long otherUser = createUser(superSession, "bd-other-" + suffix, "otherPass123", "USER",
                String.valueOf(adminBId));

        List<Map<String, Object>> usersA = JsonPath.read(
                mockMvc.perform(get("/api/users").session(sessionA))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        assertTrue(usersA.stream().anyMatch(u -> ("bd-own-" + suffix).equals(u.get("username"))));
        assertFalse(usersA.stream().anyMatch(u -> ("bd-other-" + suffix).equals(u.get("username"))));
        assertFalse(usersA.stream().anyMatch(u -> adminBUsername.equals(u.get("username"))));
        assertFalse(usersA.stream().anyMatch(u -> "admin".equals(u.get("username"))));

        mockMvc.perform(put("/api/users/" + otherUser + "/password").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"hackedPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + otherUser).with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + adminBId + "/password").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"hackedPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + ownUser + "/password").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"ownReset123\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/users").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bd-evil-admin-" + suffix + "\",\"password\":\"evilPass123\","
                                + "\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/users").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"system\",\"password\":\"systemPass123\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/users/" + ownUser + "/role").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + ownUser + "/owner").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/ownership/transfer").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resourceType\":\"PROJECT\",\"resourceId\":1,\"ownerId\":" + adminBId + "}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/users").session(userSession)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/users").with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"evil-" + suffix + "\",\"password\":\"evilPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + ownUser).with(csrf()).session(userSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());

        // 超管保护边界
        AppUser admin = userRepository.findByUsername("admin").orElseThrow();
        mockMvc.perform(post("/api/users").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bd-super2-" + suffix + "\",\"password\":\"superPass123\","
                                + "\"role\":\"SUPER_ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/users").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"system\",\"password\":\"systemPass123\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/users/" + admin.getId()).with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/" + admin.getId() + "/role").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/users/" + admin.getId() + "/password").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"newSuperPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(superSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"admin123\",\"newPassword\":\"newSuperPass123\"}"))
                .andExpect(status().isForbidden());

        // 普通管理员可改自身密码（非 403）
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(sessionA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"adminAPass123\",\"newPassword\":\"adminANewPass123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        login(adminAUsername, "adminANewPass123", "ROLE_ADMIN");
    }

    // ---------------------------------------------------------------- helpers

    private Set<String> projectNames(MockHttpSession session) throws Exception {
        List<Map<String, Object>> items = JsonPath.read(
                mockMvc.perform(get("/api/projects").param("size", "100").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        return items.stream().map(p -> String.valueOf(p.get("name"))).collect(Collectors.toSet());
    }

    private Set<String> credentialNames(MockHttpSession session) throws Exception {
        List<Map<String, Object>> items = JsonPath.read(
                mockMvc.perform(get("/api/credentials").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        return items.stream().map(p -> String.valueOf(p.get("name"))).collect(Collectors.toSet());
    }

    private Set<String> environmentNames(MockHttpSession session) throws Exception {
        List<Map<String, Object>> items = JsonPath.read(
                mockMvc.perform(get("/api/environments").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data");
        return items.stream().map(p -> String.valueOf(p.get("name"))).collect(Collectors.toSet());
    }

    private Set<Long> taskProjectIds(MockHttpSession session) throws Exception {
        List<Map<String, Object>> items = JsonPath.read(
                mockMvc.perform(get("/api/tasks").param("size", "100").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.items");
        return items.stream().map(t -> ((Number) t.get("projectId")).longValue()).collect(Collectors.toSet());
    }

    private Project saveProject(String name, long ownerId) {
        Project p = new Project();
        p.setName(name);
        p.setRepoUrl("file:///tmp/" + name + "-" + System.nanoTime());
        p.setRepoType("FILE_PATH");
        p.setBaseBranch("master");
        p.setAutoPush(true);
        p.setEnabled(true);
        p.setDeleteBatchId(0L);
        p.setOwnerId(ownerId);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(p);
    }

    private MergeTask saveTask(Long projectId, String createdByName, String status, boolean finished) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(projectId);
        task.setStatus(status);
        task.setCreatedByName(createdByName);
        task.setStepTotal(1);
        task.setStepCurrent(finished ? 1 : 0);
        task.setCreatedAt(LocalDateTime.now());
        if (finished) {
            task.setFinishedAt(LocalDateTime.now());
        }
        return taskRepository.saveAndFlush(task);
    }

    private long createUser(MockHttpSession session, String username, String password,
                            String role, String ownerId) throws Exception {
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

    private static String esc(Object value) {
        return String.valueOf(value).replace("\\", "\\\\");
    }
}
