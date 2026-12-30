package com.onebuild.cleanup;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.audit.AuditLogRepository;
import com.onebuild.config.AppProperties;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskLog;
import com.onebuild.task.TaskLogRepository;
import com.onebuild.task.TaskStep;
import com.onebuild.task.TaskStepRepository;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sprint 2.4 清理机制端到端验收（design §4.4 / §12）：
 * 真实 FILE_PATH Git 仓库 + SpringBootTest + MockMvc，覆盖默认策略、校验、dry-run、实际删除、
 * 忙碌 409 与任务/日志保留清理。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-sprint24-cleanup/logs/one-build.log",
        "one-build.workspace.root=target/test-home-sprint24-cleanup/workspace-root",
        "test.context=sprint24-cleanup"})
@AutoConfigureMockMvc
@WithMockUser(username = "admin", roles = "SUPER_ADMIN")
class Sprint24CleanupIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String OLD_A = "auto_merge/old_a_111111";
    private static final String KEEP_B = "auto_merge/keep_b_222222";
    private static final String RECENT_C = "auto_merge/recent_c_333333";
    private static final String NEWER_EXPIRED = "auto_merge/newer_expired_555555";
    private static final String FEATURE = "feature/other";

    static {
        try {
            Path home = Paths.get("target", "test-home-sprint24-cleanup").toAbsolutePath().normalize();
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
    private ProjectRepository projectRepository;
    @Autowired
    private AutoBranchRepository autoBranchRepository;
    @Autowired
    private BranchCleanupPolicyRepository policyRepository;
    @Autowired
    private ProjectLockRepository lockRepository;
    @Autowired
    private AuditLogRepository auditLogRepository;
    @Autowired
    private MergeTaskRepository taskRepository;
    @Autowired
    private TaskLogRepository taskLogRepository;
    @Autowired
    private TaskStepRepository taskStepRepository;
    @Autowired
    private TaskRetentionService taskRetentionService;

    private GitCommandRunner runner;
    private Path repo;
    private Project project;

    @BeforeEach
    void setUp() throws Exception {
        auditLogRepository.deleteAll();
        lockRepository.deleteAll();
        runner = new GitCommandRunner(props);
        repo = temp.resolve("cleanup-src-" + System.nanoTime());
        Files.createDirectories(repo);
        git(Map.of(), "init", "-b", "master", ".");
        git(Map.of(), "config", "user.email", "it@local");
        git(Map.of(), "config", "user.name", "it");
        Files.writeString(repo.resolve("build.txt"), "base\n");
        git(Map.of(), "add", ".");
        git(Map.of(), "commit", "-m", "base");

        createDatedBranch(OLD_A, 90);
        createDatedBranch(KEEP_B, 90);
        createDatedBranch(RECENT_C, 5);
        createDatedBranch(NEWER_EXPIRED, 90);
        createDatedBranch(FEATURE, 90);
        git(Map.of(), "checkout", "master");

        project = new Project();
        project.setName("cleanup-" + System.nanoTime());
        project.setRepoUrl(repo.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now(ZONE));
        project.setUpdatedAt(LocalDateTime.now(ZONE));
        project = projectRepository.saveAndFlush(project);

        autoBranch(OLD_A, 90, 90);
        autoBranch(KEEP_B, 40, 90);
        autoBranch(RECENT_C, 5, 5);
        autoBranch(NEWER_EXPIRED, 35, 90);
    }

    @Test
    void defaultPolicyReturnsGlobalDefaultsAndDryRunKeepsGitAndLocksUntouched() throws Exception {
        mockMvc.perform(get("/api/projects/" + project.getId() + "/cleanup-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.configured").value(false))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.retentionDays").value(30))
                .andExpect(jsonPath("$.data.timeBasis").value("LAST_COMMIT_OR_LAST_USED"))
                .andExpect(jsonPath("$.data.triggerEvents.length()").value(1))
                .andExpect(jsonPath("$.data.triggerEvents[0]").value("DAILY"))
                .andExpect(jsonPath("$.data.keepLatestCount").value(20))
                .andExpect(jsonPath("$.data.dailyCron").value("0 0 3 * * *"))
                .andExpect(jsonPath("$.data.effectiveIncludeRegex").value("^\\Qauto_merge/\\E.*"));

        String body = runCleanup("{}");
        Map<String, Object> data = readData(body);
        assertEquals(true, data.get("dryRun"));
        assertEquals("MANUAL", data.get("triggerEvent"));
        assertEquals("protected-base", candidate(body, "master").get("reason"));
        assertEquals("keep-latest", candidate(body, OLD_A).get("reason"));
        assertEquals("not-expired", candidate(body, RECENT_C).get("reason"));
        assertEquals("not-matched", candidate(body, FEATURE).get("reason"));
        assertTrue(((List<?>) data.get("deleted")).isEmpty());
        assertTrue(branchExists(OLD_A), "dry-run 不得删除 Git 分支");
        assertFalse(lockRepository.findById(project.getId()).isPresent(), "dry-run 不得新增系统锁");
    }

    @Test
    void savePolicyValidatesAndRestrictsToAdmin() throws Exception {
        String valid = "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_USED\","
                + "\"triggerEvents\":[\"MANUAL\",\"DEPLOY_AFTER\"],"
                + "\"keepLatestCount\":1,\"excludeRegex\":\"keep\"}";
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(valid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.timeBasis").value("LAST_USED"))
                .andExpect(jsonPath("$.data.keepLatestCount").value(1))
                .andExpect(jsonPath("$.data.excludeRegex").value("keep"))
                .andExpect(jsonPath("$.data.triggerEvents.length()").value(2))
                .andExpect(jsonPath("$.data.triggerEvents[0]").value("MANUAL"))
                .andExpect(jsonPath("$.data.triggerEvents[1]").value("DEPLOY_AFTER"));
        BranchCleanupPolicy saved = policyRepository.findByProjectId(project.getId()).orElseThrow();
        assertNotNull(saved.getOwnerId());

        String base = "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":1}";
        assertBadPolicy(base, "\"includeRegex\":\"[\"");
        assertBadPolicy(base, "\"excludeRegex\":\"[\"");
        assertBadPolicy(base.replace("\"retentionDays\":30", "\"retentionDays\":0"), "");
        assertBadPolicy(base.replace("\"keepLatestCount\":1", "\"keepLatestCount\":-1"), "");
        assertBadPolicy(base.replace("\"triggerEvents\":[\"MANUAL\"]", "\"triggerEvents\":[]"), "");

        String url = "/api/projects/" + project.getId() + "/cleanup-policy";
        mockMvc.perform(get(url).with(user("u1").roles("USER"))).andExpect(status().isForbidden());
        mockMvc.perform(put(url).with(csrf()).with(user("u1").roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(valid))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/" + project.getId() + "/cleanup/run")
                        .with(csrf()).with(user("u1").roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void dryRunReportsExpiryExcludeAndKeepLatestWithoutDeleting() throws Exception {
        saveCustomPolicy(1);
        String body = runCleanup("{}");
        assertEquals("expired", candidate(body, OLD_A).get("reason"));
        assertEquals("DELETE", candidate(body, OLD_A).get("action"));
        assertEquals("excluded-regex", candidate(body, KEEP_B).get("reason"));
        assertEquals("SKIP", candidate(body, KEEP_B).get("action"));
        assertEquals("keep-latest", candidate(body, NEWER_EXPIRED).get("reason"));
        assertEquals("not-expired", candidate(body, RECENT_C).get("reason"));
        assertEquals("protected-base", candidate(body, "master").get("reason"));
        assertEquals("not-matched", candidate(body, FEATURE).get("reason"));
        assertTrue(((List<?>) readData(body).get("deleted")).isEmpty());
        assertTrue(branchExists(OLD_A));
        assertFalse(lockRepository.findById(project.getId()).isPresent());
    }

    @Test
    void actualRunDeletesEligibleBranchMarksRecordAndWritesAudit() throws Exception {
        saveCustomPolicy(1);
        String body = runCleanup("{\"dryRun\":false}");
        Map<String, Object> data = readData(body);
        assertEquals(false, data.get("dryRun"));
        assertEquals(List.of(OLD_A), deletedBranches(body));
        assertFalse(branchExists(OLD_A), "过期分支应被真实删除");
        assertTrue(branchExists(KEEP_B), "排除正则保护的分支不得删除");
        assertTrue(branchExists(NEWER_EXPIRED), "keepLatestCount 保护的分支不得删除");
        assertTrue(branchExists(RECENT_C), "未过期分支不得删除");
        assertTrue(branchExists("master"), "基准分支不得删除");
        assertTrue(autoBranchRepository.findByProjectId(project.getId()).stream()
                .filter(r -> OLD_A.equals(r.getBranchName()))
                .allMatch(r -> Boolean.TRUE.equals(r.getDeleted())));
        assertTrue(autoBranchRepository.findByProjectId(project.getId()).stream()
                .filter(r -> KEEP_B.equals(r.getBranchName()))
                .allMatch(r -> !Boolean.TRUE.equals(r.getDeleted())));
        assertFalse(lockRepository.findById(project.getId()).isPresent(), "系统锁应释放");
        assertTrue(auditLogRepository.findAll().stream()
                .anyMatch(a -> "CLEANUP".equals(a.getAction())
                        && "BRANCH".equals(a.getTargetType())
                        && "admin".equals(a.getActor())));
    }

    @Test
    void lastCommitBasisUsesGitCommitTimeRatherThanLastUsed() throws Exception {
        String divergence = "auto_merge/old_commit_recent_use_777777";
        createDatedBranch(divergence, 90);
        git(Map.of(), "checkout", "master");
        autoBranch(divergence, 1, 90);

        String lastCommitPolicy = "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT\","
                + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":0}";
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(lastCommitPolicy))
                .andExpect(status().isOk());
        String byCommit = runCleanup("{}");
        assertEquals("expired", candidate(byCommit, divergence).get("reason"));
        assertEquals("DELETE", candidate(byCommit, divergence).get("action"));
        assertEquals("expired", candidate(byCommit, OLD_A).get("reason"));

        String lastUsedPolicy = lastCommitPolicy.replace("LAST_COMMIT", "LAST_USED");
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(lastUsedPolicy))
                .andExpect(status().isOk());
        String byUsed = runCleanup("{}");
        assertEquals("not-expired", candidate(byUsed, divergence).get("reason"));
        assertTrue(branchExists(divergence), "dry-run 与 LAST_USED 下不得删除分支");
    }

    @Test
    void lastCommitOrLastUsedWithoutRecordFallsBackToCommitTime() throws Exception {
        String noRecord = "auto_merge/old_no_record_666666";
        createDatedBranch(noRecord, 90);
        String recentUse = "auto_merge/old_recent_use_777777";
        createDatedBranch(recentUse, 90);
        autoBranch(recentUse, 1, 90);

        String policy = "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_COMMIT_OR_LAST_USED\","
                + "\"triggerEvents\":[\"MANUAL\"],\"keepLatestCount\":0}";
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(policy))
                .andExpect(status().isOk());
        String body = runCleanup("{}");
        assertEquals("expired", candidate(body, noRecord).get("reason"),
                "没有合并/使用记录时按提交时间判定");
        assertEquals("DELETE", candidate(body, noRecord).get("action"));
        assertEquals("not-expired", candidate(body, recentUse).get("reason"),
                "最近 30 日内有合并/使用记录时不清理");
        assertEquals("SKIP", candidate(body, recentUse).get("action"));
    }

    @Test
    void manualActualRunReturnsProjectBusyWhenTaskLockHeldThenRecovers() throws Exception {
        saveCustomPolicy(0);
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(project.getId());
        lock.setTaskId(1L);
        lock.setAcquiredBy(1L);
        lock.setAcquiredAt(LocalDateTime.now(ZONE));
        lockRepository.saveAndFlush(lock);

        mockMvc.perform(post("/api/projects/" + project.getId() + "/cleanup/run").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"dryRun\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("项目忙碌")));
        assertTrue(branchExists(OLD_A), "忙碌时不得删除分支");

        // dry-run 允许在项目忙碌时只读预览
        assertEquals("expired", candidate(runCleanup("{}"), OLD_A).get("reason"));

        lockRepository.deleteById(project.getId());
        String body = runCleanup("{\"dryRun\":false}");
        assertEquals(List.of(OLD_A, NEWER_EXPIRED).size(), deletedBranches(body).size());
        assertTrue(deletedBranches(body).containsAll(List.of(OLD_A, NEWER_EXPIRED)));
        assertFalse(branchExists(OLD_A));
        assertFalse(branchExists(NEWER_EXPIRED));
    }

    @Test
    void taskRetentionPurgeExpiredRemovesOldTerminalTasksLogsAndSteps() throws Exception {
        LocalDateTime now = LocalDateTime.now(ZONE);
        MergeTask old = terminalTask("SUCCESS", now.minusDays(200));
        MergeTask recent = terminalTask("FAILED", now.minusDays(10));
        MergeTask oldRunning = terminalTask("EXECUTING", now.minusDays(300));
        addTaskChildren(old.getId(), "OLD_LOG", "OLD_STEP");
        addTaskChildren(recent.getId(), "RECENT_LOG", "RECENT_STEP");
        addTaskChildren(oldRunning.getId(), "RUNNING_LOG", "RUNNING_STEP");

        int purged = taskRetentionService.purgeExpired(180);
        assertEquals(1, purged);
        assertFalse(taskRepository.findById(old.getId()).isPresent());
        assertFalse(taskLogRepository.findAll().stream().anyMatch(l -> old.getId().equals(l.getTaskId())));
        assertFalse(taskStepRepository.findAll().stream().anyMatch(s -> old.getId().equals(s.getTaskId())));
        assertTrue(taskRepository.findById(recent.getId()).isPresent());
        assertTrue(taskRepository.findById(oldRunning.getId()).isPresent());
        assertTrue(taskLogRepository.findAll().stream()
                .anyMatch(l -> recent.getId().equals(l.getTaskId()) && "RECENT_LOG".equals(l.getContent())));
        assertTrue(taskStepRepository.findAll().stream()
                .anyMatch(s -> recent.getId().equals(s.getTaskId()) && "RECENT_STEP".equals(s.getName())));
        assertTrue(auditLogRepository.findAll().stream()
                .anyMatch(a -> "CLEANUP".equals(a.getAction()) && "TASK".equals(a.getTargetType())));
    }

    private void saveCustomPolicy(int keepLatest) throws Exception {
        String body = "{\"enabled\":true,\"retentionDays\":30,\"timeBasis\":\"LAST_USED\","
                + "\"triggerEvents\":[\"MANUAL\",\"DEPLOY_AFTER\"],"
                + "\"keepLatestCount\":" + keepLatest + ",\"excludeRegex\":\"keep\"}";
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    private void assertBadPolicy(String base, String extra) throws Exception {
        String body = extra.isEmpty() ? base
                : base.substring(0, base.length() - 1) + "," + extra + "}";
        mockMvc.perform(put("/api/projects/" + project.getId() + "/cleanup-policy").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    private String runCleanup(String body) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/" + project.getId() + "/cleanup/run")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return result.getResponse().getContentAsString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readData(String body) {
        return JsonPath.read(body, "$.data");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> candidate(String body, String branch) {
        List<Map<String, Object>> candidates = JsonPath.read(body, "$.data.candidates");
        return candidates.stream()
                .filter(item -> branch.equals(item.get("branch")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing candidate " + branch + " in " + candidates));
    }

    @SuppressWarnings("unchecked")
    private static List<String> deletedBranches(String body) {
        List<Map<String, Object>> deleted = JsonPath.read(body, "$.data.deleted");
        return deleted.stream().map(item -> String.valueOf(item.get("branch"))).toList();
    }

    private void createDatedBranch(String branch, int daysAgo) {
        git(dateEnv(daysAgo), "checkout", "-b", branch);
        git(dateEnv(daysAgo), "commit", "--allow-empty", "-m", "commit " + branch);
        git(Map.of(), "checkout", "master");
    }

    private static Map<String, String> dateEnv(int daysAgo) {
        String date = LocalDateTime.now(ZONE).minusDays(daysAgo).atZone(ZONE)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        return Map.of("GIT_AUTHOR_DATE", date, "GIT_COMMITTER_DATE", date);
    }

    private void autoBranch(String branch, int lastUsedDaysAgo, int createdDaysAgo) {
        AutoBranch record = new AutoBranch();
        record.setProjectId(project.getId());
        record.setBranchName(branch);
        record.setBaseBranch("master");
        record.setDeleted(false);
        record.setLastUsedAt(LocalDateTime.now(ZONE).minusDays(lastUsedDaysAgo));
        record.setCreatedAt(LocalDateTime.now(ZONE).minusDays(createdDaysAgo));
        autoBranchRepository.saveAndFlush(record);
    }

    private MergeTask terminalTask(String status, LocalDateTime time) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setStatus(status);
        task.setCreatedAt(time.minusMinutes(1));
        task.setFinishedAt(time);
        return taskRepository.saveAndFlush(task);
    }

    private void addTaskChildren(Long taskId, String logContent, String stepName) {
        TaskLog log = new TaskLog();
        log.setTaskId(taskId);
        log.setLevel("INFO");
        log.setStep("step0");
        log.setContent(logContent);
        log.setCreatedAt(LocalDateTime.now(ZONE));
        taskLogRepository.saveAndFlush(log);

        TaskStep step = new TaskStep();
        step.setTaskId(taskId);
        step.setStepIndex(0);
        step.setName(stepName);
        step.setStatus("SUCCESS");
        taskStepRepository.saveAndFlush(step);
    }

    private boolean branchExists(String branch) {
        GitResult result = runner.run(repo, "cleanup-check:" + repo,
                "git", "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
        return result.ok();
    }

    private void git(Map<String, String> env, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        GitResult result = runner.run(repo, "cleanup-init:" + repo, env, 0, command);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
    }
}
