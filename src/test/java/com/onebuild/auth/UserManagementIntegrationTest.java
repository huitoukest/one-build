package com.onebuild.auth;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 简单用户管理验收：管理员创建/重置/禁用、bcrypt 存储与旧 md5 惰性升级、普通用户登录改密与最小权限。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-users/logs/one-build.log",
        "one-build.workspace.root=target/test-home-users/workspace-root",
        "test.context=users"})
@AutoConfigureMockMvc
class UserManagementIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-users").toAbsolutePath().normalize();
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
    private AppUserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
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

    @Test
    void adminCreatesUserWithBcryptAndUserCanLoginAndChangeOwnPassword() throws Exception {
        MockHttpSession adminSession = loginAdmin();
        String username = "alice-" + System.nanoTime();
        String initialPassword = "alicePass123";
        MvcResult created = mockMvc.perform(post("/api/users").with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + initialPassword + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value(username))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andReturn();
        String body = created.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("password"), "响应不得包含密码或哈希字段: " + body);
        long userId = ((Number) JsonPath.read(body, "$.data.id")).longValue();

        AppUser saved = userRepository.findById(userId).orElseThrow();
        String hash = saved.getPasswordHash();
        assertTrue(hash.startsWith("$2"), hash);
        assertEquals(60, hash.length(), hash);
        assertFalse(hash.contains(initialPassword), "数据库不得存储明文");
        assertTrue(passwordEncoder.matches(initialPassword, hash));

        MockHttpSession session = new MockHttpSession();
        login(username, initialPassword, session, "ROLE_USER");
        mockMvc.perform(get("/api/auth/me").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value(username));

        // 普通用户修改自身密码：旧会话失效，新密码可登录
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"" + initialPassword
                                + "\",\"newPassword\":\"aliceNewPass456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        AppUser changed = userRepository.findById(userId).orElseThrow();
        assertTrue(changed.getPasswordHash().startsWith("$2"));
        assertTrue(passwordEncoder.matches("aliceNewPass456", changed.getPasswordHash()));
        assertEquals(1, changed.getSessionVersion());
        login(username, "aliceNewPass456", new MockHttpSession(), "ROLE_USER");
        mockMvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username
                                + "\",\"password\":\"" + initialPassword + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminResetsPasswordAndDisablesUserInvalidatingSession() throws Exception {
        MockHttpSession adminSession = loginAdmin();
        String username = "bob-" + System.nanoTime();
        long userId = createUserViaApi(adminSession, username, "bobPass123");
        AppUser before = userRepository.findById(userId).orElseThrow();
        String oldHash = before.getPasswordHash();

        mockMvc.perform(put("/api/users/" + userId + "/password").with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"bobReset789\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist());
        AppUser afterReset = userRepository.findById(userId).orElseThrow();
        assertTrue(afterReset.getPasswordHash().startsWith("$2"));
        assertFalse(oldHash.equals(afterReset.getPasswordHash()));
        assertTrue(passwordEncoder.matches("bobReset789", afterReset.getPasswordHash()));
        assertEquals(1, afterReset.getSessionVersion());
        mockMvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"bobPass123\"}"))
                .andExpect(status().isUnauthorized());

        MockHttpSession session = new MockHttpSession();
        login(username, "bobReset789", session, "ROLE_USER");
        mockMvc.perform(get("/api/auth/me").session(session)).andExpect(status().isOk());

        mockMvc.perform(put("/api/users/" + userId).with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        AppUser disabled = userRepository.findById(userId).orElseThrow();
        assertFalse(disabled.getEnabled());
        assertEquals(2, disabled.getSessionVersion());
        mockMvc.perform(get("/api/auth/me").session(session))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"bobReset789\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminCannotDisableAdminAccountAndDuplicateUsernameConflicts() throws Exception {
        MockHttpSession adminSession = loginAdmin();
        String admin = props.getAdmin().getUsername();
        AppUser adminRow = userRepository.findByUsername(admin).orElseThrow();
        mockMvc.perform(put("/api/users/" + adminRow.getId()).with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());

        String username = "dup-" + System.nanoTime();
        createUserViaApi(adminSession, username, "dupPass123");
        mockMvc.perform(post("/api/users").with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"dupPass123\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/users").with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"shortpwd-" + System.nanoTime() + "\",\"password\":\"123\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void legacyMd5PasswordIsUpgradedToBcryptOnLogin() throws Exception {
        String username = "legacy-" + System.nanoTime();
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(new Md5SaltPasswordEncoder().encode("legacyPass123"));
        user.setRole("USER");
        user.setEnabled(true);
        user.setSessionVersion(0);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userRepository.saveAndFlush(user);

        login(username, "legacyPass123", new MockHttpSession(), "ROLE_USER");
        AppUser converted = userRepository.findByUsername(username).orElseThrow();
        assertTrue(converted.getPasswordHash().startsWith("$2"),
                "旧 md5 行应在成功登录后升级为 bcrypt: " + converted.getPasswordHash());
        assertEquals(0, converted.getSessionVersion(), "惰性升级不改变 session_version");
        assertTrue(passwordEncoder.matches("legacyPass123", converted.getPasswordHash()));

        // 旧 bcrypt 行可校验且保持不降级
        String bcryptUser = "bcrypt-" + System.nanoTime();
        AppUser existing = new AppUser();
        existing.setUsername(bcryptUser);
        String bcryptHash = new BCryptPasswordEncoder().encode("bcryptPass123");
        existing.setPasswordHash(bcryptHash);
        existing.setRole("USER");
        existing.setEnabled(true);
        existing.setSessionVersion(0);
        existing.setCreatedAt(LocalDateTime.now());
        existing.setUpdatedAt(LocalDateTime.now());
        userRepository.saveAndFlush(existing);

        login(bcryptUser, "bcryptPass123", new MockHttpSession(), "ROLE_USER");
        assertEquals(bcryptHash, userRepository.findByUsername(bcryptUser).orElseThrow().getPasswordHash());
    }

    @Test
    @WithMockUser(username = "carol", roles = "USER")
    void normalUserCanSelectDeployAndReadTaskLogs() throws Exception {
        Path repo = temp.resolve("user-deploy-repo");
        Files.createDirectories(repo);
        git(repo, "init", "-b", "master", ".");
        git(repo, "config", "user.email", "it@local");
        git(repo, "config", "user.name", "it");
        Files.writeString(repo.resolve("f.txt"), "base\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "base");
        git(repo, "checkout", "-b", "a1");
        Files.writeString(repo.resolve("f.txt"), "a1\n");
        git(repo, "commit", "-am", "a1");
        git(repo, "checkout", "master");

        long suffix = System.nanoTime();
        Project project = new Project();
        project.setName("user-deploy-" + suffix);
        project.setRepoUrl(repo.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projectRepository.saveAndFlush(project);

        Environment env = new Environment();
        env.setName("user-env-" + suffix);
        env.setEnvKey("user-env-" + suffix);
        env.setEnvJson("{}");
        env.setEnabled(true);
        env.setDeleteBatchId(0L);
        env.setCreatedAt(LocalDateTime.now());
        env.setUpdatedAt(LocalDateTime.now());
        env = environmentRepository.saveAndFlush(env);

        TriggerConfig config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(env.getId());
        config.setEnabled(true);
        config.setOverallTimeoutSeconds(120);
        config.setDeleteBatchId(0L);
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.saveAndFlush(config);

        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(900);
        step.setStepCategory(3);
        step.setSortValue(10);
        step.setName("user-deploy-step");
        step.setStepType("SCRIPT");
        step.setConfigJson("{\"command\":\"echo USER_DEPLOY_OK\",\"shell\":\"auto\"}");
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(60);
        step.setPollIntervalSeconds(0);
        step.setEnabled(true);
        step.setDeleteBatchId(0L);
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        stepRepository.saveAndFlush(step);

        mockMvc.perform(get("/api/projects/" + project.getId())).andExpect(status().isOk());
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + env.getId() + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("a1"));

        MvcResult triggered = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":" + env.getId()
                                + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.createdByName").value("carol"))
                .andReturn();
        long taskId = ((Number) JsonPath.read(
                triggered.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();

        String status = "";
        for (int i = 0; i < 300; i++) {
            status = JsonPath.read(mockMvc.perform(get("/api/tasks/" + taskId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                    "$.data.task.status");
            if ("SUCCESS".equals(status)) {
                break;
            }
            if (!"PENDING".equals(status) && !"PREPARING".equals(status)
                    && !"MERGING".equals(status) && !"EXECUTING".equals(status)) {
                throw new AssertionError("普通用户部署未成功: " + status);
            }
            Thread.sleep(100);
        }
        assertTrue("SUCCESS".equals(status), "普通用户部署应成功，实际: " + status);
        mockMvc.perform(get("/api/tasks/" + taskId + "/logs").param("limit", "3000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].content", hasItem(containsString("USER_DEPLOY_OK"))));
    }

    @Test
    @WithMockUser(username = "carol", roles = "USER")
    void normalUserCanDeployAndViewButCannotConfigureOrManageUsers() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roles[0]").value("ROLE_USER"));
        mockMvc.perform(get("/api/projects")).andExpect(status().isOk());
        mockMvc.perform(get("/api/tasks")).andExpect(status().isOk());
        // 项目选入 / 切换环境 / 触发接口对普通用户开放（不存在项目返回 404/400 而非 403）
        mockMvc.perform(put("/api/projects/999999/selection").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":1,\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(put("/api/projects/999999/current-environment").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":1}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":999999,\"environmentId\":1,\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isBadRequest());

        // 管理/配置接口全部拒绝
        mockMvc.perform(get("/api/users")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/users").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"evil\",\"password\":\"evilPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/users/1/password").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"evilPass123\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/credentials")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/credentials").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/environments")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/environments").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trigger-configs").param("projectId", "1").param("environmentId", "1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/trigger-configs").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"evil\",\"repoUrl\":\"/tmp/x\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/999999").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/recycle")).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/999999/workspace-tree")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/merge-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":999999,\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isForbidden());
        // 2.4 管理员专属接口全部拒绝普通用户
        mockMvc.perform(get("/api/audit-logs")).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/projects/999999/cleanup-policy"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/999999/cleanup/run").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/tasks/999999/force-cancel").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"test\"}"))
                .andExpect(status().isForbidden());
    }

    private MockHttpSession loginAdmin() throws Exception {
        MockHttpSession session = new MockHttpSession();
        login(props.getAdmin().getUsername(), props.getAdmin().getPassword(), session, "ROLE_SUPER_ADMIN");
        return session;
    }

    private long createUserViaApi(MockHttpSession adminSession, String username, String password)
            throws Exception {
        MvcResult created = mockMvc.perform(post("/api/users").with(csrf()).session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andReturn();
        return ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();
    }

    private void login(String username, String password, MockHttpSession session, String expectedRole)
            throws Exception {
        mockMvc.perform(post("/api/auth/login").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.roles[0]").value(expectedRole));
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
