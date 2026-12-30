package com.onebuild.project;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.audit.AuditLogRepository;
import com.onebuild.auth.AppUserRepository;
import com.onebuild.cleanup.BranchCleanupPolicyRepository;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.4 资源归属字段预留与审计埋点验收（design §3.3 / §4.3.2 / §4.6 / §12）。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint24-owner/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint24-owner/workspace-root",
        "test.context=sprint24-owner"})
@AutoConfigureMockMvc
@WithMockUser(username = "admin", roles = "SUPER_ADMIN")
class Sprint24OwnershipAuditIntegrationTest {

    private static final String SECRET = "s3cr3t-owner-token";

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint24-owner").toAbsolutePath().normalize();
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
    private AppUserRepository appUserRepository;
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
    private AuditLogRepository auditLogRepository;

    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        auditLogRepository.deleteAll();
        GitCommandRunner runner = new GitCommandRunner(props);
        repo = temp.resolve("owner-src-" + System.nanoTime());
        Files.createDirectories(repo);
        git(runner, "init", "-b", "master", ".");
        git(runner, "config", "user.email", "it@local");
        git(runner, "config", "user.name", "it");
        Files.writeString(repo.resolve("build.txt"), "base\n");
        git(runner, "add", ".");
        git(runner, "commit", "-m", "base");
    }

    @Test
    void apiCreatedResourcesCarryOwnerIdAndAuditTrailWithoutSecret() throws Exception {
        String suffix = String.valueOf(System.nanoTime());

        long credentialId = id(postJson("/api/credentials", "{\"name\":\"owner-cred-" + suffix
                + "\",\"authType\":\"TOKEN\",\"username\":\"it\",\"secret\":\"" + SECRET + "\"}"));
        Credential credential = credentialRepository.findById(credentialId).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, credential.getOwnerId());

        long envId = id(postJson("/api/environments", "{\"name\":\"owner-env-" + suffix
                + "\",\"envKey\":\"owner_env_" + suffix + "\",\"env\":{\"K\":\"V\"}}"));
        Environment environment = environmentRepository.findById(envId).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, environment.getOwnerId());

        long targetEnvId = id(postJson("/api/environments", "{\"name\":\"owner-env2-" + suffix
                + "\",\"envKey\":\"owner_env2_" + suffix + "\",\"env\":{\"K\":\"V2\"}}"));
        assertEquals(OwnerService.SYSTEM_OWNER_ID,
                environmentRepository.findById(targetEnvId).orElseThrow().getOwnerId());

        long projectId = id(postJson("/api/projects", "{\"name\":\"owner-project-" + suffix
                + "\",\"repoUrl\":\"" + repo.toString().replace("\\", "\\\\")
                + "\",\"repoType\":\"FILE_PATH\",\"baseBranch\":\"master\","
                + "\"credentialId\":" + credentialId + "}"));
        Project project = projectRepository.findById(projectId).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, project.getOwnerId());
        mockMvc.perform(get("/api/projects/" + projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerId").value(OwnerService.SYSTEM_OWNER_ID));

        long configId = id(postJson("/api/trigger-configs", "{\"projectId\":" + projectId
                + ",\"environmentId\":" + envId
                + ",\"overallTimeoutSeconds\":120,\"enabled\":true}"));
        TriggerConfig config = configRepository.findById(configId).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, config.getOwnerId());
        mockMvc.perform(get("/api/trigger-configs").param("projectId", String.valueOf(projectId))
                        .param("environmentId", String.valueOf(envId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.config.ownerId").value(OwnerService.SYSTEM_OWNER_ID));

        // 新增用户步骤：归属随配置（超管/系统占位 0）
        MvcResult stepResult = mockMvc.perform(post("/api/trigger-configs/" + configId + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"归属脚本步骤\",\"stepCategory\":3,\"sortValue\":10,"
                                + "\"mode\":\"SCRIPT\",\"command\":\"echo OWNER\","
                                + "\"shell\":\"auto\",\"workdir\":\".\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerId").value(OwnerService.SYSTEM_OWNER_ID))
                .andReturn();
        int stepIndex = ((Number) JsonPath.read(
                stepResult.getResponse().getContentAsString(), "$.data.stepIndex")).intValue();
        TriggerStep step = stepRepository.findByTriggerConfigIdAndStepIndexAndDeleteBatchId(
                configId, stepIndex, 0L).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, step.getOwnerId());

        // 更新配置：归属保持不变
        mockMvc.perform(put("/api/trigger-configs/" + configId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + projectId + ",\"environmentId\":" + envId
                                + ",\"overallTimeoutSeconds\":180,\"enabled\":true}"))
                .andExpect(status().isOk());
        assertEquals(OwnerService.SYSTEM_OWNER_ID,
                configRepository.findById(configId).orElseThrow().getOwnerId());

        // 复制配置：副本配置及复制步骤归属项目归属（超管/系统占位 0）
        long copyId = id(postJson("/api/trigger-configs/" + configId + "/copy",
                "{\"targetEnvironmentId\":" + targetEnvId + "}"));
        TriggerConfig copy = configRepository.findById(copyId).orElseThrow();
        assertEquals(OwnerService.SYSTEM_OWNER_ID, copy.getOwnerId());
        List<TriggerStep> copiedSteps = stepRepository.findByTriggerConfigIdOrderByStepIndexAsc(copyId);
        assertFalse(copiedSteps.isEmpty());
        assertTrue(copiedSteps.stream()
                        .allMatch(s -> OwnerService.SYSTEM_OWNER_ID == (s.getOwnerId() == null ? 0L : s.getOwnerId())),
                "复制配置的所有步骤应归属项目归属");

        // 清理策略归属项目归属（超管/系统占位 0）
        mockMvc.perform(put("/api/projects/" + projectId + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                                + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerId").value(OwnerService.SYSTEM_OWNER_ID));
        assertEquals(OwnerService.SYSTEM_OWNER_ID,
                policyRepository.findByProjectId(projectId).orElseThrow().getOwnerId());

        // 审计埋点覆盖核心动作，且凭证 detail 不含明文
        List<Map<String, Object>> audits = JsonPath.read(
                mockMvc.perform(get("/api/audit-logs").param("size", "100"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(0))
                        .andReturn().getResponse().getContentAsString(),
                "$.data.items");
        assertAudit(audits, "CREATE", "PROJECT", String.valueOf(projectId));
        assertAudit(audits, "CREATE", "ENVIRONMENT", String.valueOf(envId));
        assertAudit(audits, "CREATE", "CREDENTIAL", String.valueOf(credentialId));
        assertAudit(audits, "CREATE", "CONFIG", String.valueOf(configId));
        assertAudit(audits, "UPDATE", "CONFIG", String.valueOf(configId));
        assertAudit(audits, "CREATE", "STEP", String.valueOf(step.getId()));
        assertAudit(audits, "UPDATE", "CLEANUP_POLICY", String.valueOf(projectId));
        assertTrue(audits.stream()
                .filter(a -> "CREDENTIAL".equals(a.get("targetType")))
                .allMatch(a -> !String.valueOf(a.get("detail")).contains(SECRET)),
                "凭证审计详情不得包含 secret 明文");

        mockMvc.perform(get("/api/audit-logs").with(user("u1").roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void ownerServiceReturnsSystemPlaceholderForSystemAndUnknownAndSuperAdmin() {
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.ownerIdOf(null));
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.ownerIdOf(""));
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.ownerIdOf("system"));
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.ownerIdOf("unknown-user-" + System.nanoTime()));
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.ownerIdOf("admin"));
        assertEquals(OwnerService.SYSTEM_OWNER_ID, ownerService.currentOwnerId());
    }

    private void assertAudit(List<Map<String, Object>> items, String action,
                             String targetType, String targetId) {
        assertTrue(items.stream().anyMatch(a -> action.equals(a.get("action"))
                        && targetType.equals(a.get("targetType"))
                        && targetId.equals(String.valueOf(a.get("targetId")))
                        && "admin".equals(a.get("actor"))),
                "缺少审计埋点: " + action + "/" + targetType + "/" + targetId + " in " + items);
    }

    private long id(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.data.id")).longValue();
    }

    private MvcResult postJson(String url, String body) throws Exception {
        return mockMvc.perform(post(url).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
    }

    private void git(GitCommandRunner runner, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        GitResult result = runner.run(repo, "owner-init:" + repo, command);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
    }
}
