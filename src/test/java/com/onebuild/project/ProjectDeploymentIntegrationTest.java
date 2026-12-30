package com.onebuild.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.junit.jupiter.api.Test;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 项目部署环境指针、选入与最近成功的后端集成验收。
 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-projectdeploy/logs/one-build.log",
        "one-build.workspace.root=target/test-home-projectdeploy/workspace-root",
        "test.context=projectdeploy"})
@AutoConfigureMockMvc
class ProjectDeploymentIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-projectdeploy").toAbsolutePath().normalize();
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
    private MergeTaskRepository taskRepository;
    @Autowired
    private ProjectDeploymentStateRepository stateRepository;
    @Autowired
    private ProjectEnvironmentSelectionRepository selectionRepository;

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void contextFallsBackToFirstSelectableWithoutWritingState() throws Exception {
        Project project = newProject("ctx");
        Environment env = configuredEnvironment(project, "ctx-env", "ctx-key");

        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(env.getId()))
                .andExpect(jsonPath("$.data.selection.environmentId").value(env.getId()))
                .andExpect(jsonPath("$.data.selection.sourceBranches").isArray())
                .andExpect(jsonPath("$.data.selection.sourceBranches.length()").value(0))
                .andExpect(jsonPath("$.data.lastSuccess.taskId").value((Object) null))
                .andExpect(jsonPath("$.data.lastSuccess.sourceBranches.length()").value(0));

        assertFalse(stateRepository.findById(project.getId()).isPresent(),
                "首屏回退当前环境不应写库");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void currentEnvAndSelectionAreSharedDedupedSortedAndTrimmed() throws Exception {
        Project project = newProject("shared");
        Environment env = configuredEnvironment(project, "shared-env", "shared-key");

        mockMvc.perform(put("/api/projects/" + project.getId() + "/current-environment")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(currentBody(env.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(env.getId()));

        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(env.getId(), "b", "a", "a", "", "  ", " c ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("a"))
                .andExpect(jsonPath("$.data.sourceBranches[1]").value("b"))
                .andExpect(jsonPath("$.data.sourceBranches[2]").value("c"));

        mockMvc.perform(get("/api/projects/" + project.getId() + "/selection")
                        .param("environmentId", String.valueOf(env.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(3))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("a"));

        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(env.getId()))
                .andExpect(jsonPath("$.data.selection.sourceBranches[0]").value("a"));

        assertEquals(1, selectionRepository.findByProjectId(project.getId()).size(),
                "同一项目+环境只有一份选入");
        assertEquals("admin", selectionRepository
                .findByProjectIdAndEnvironmentId(project.getId(), env.getId())
                .orElseThrow().getUpdatedBy());
        assertEquals("admin", stateRepository.findById(project.getId())
                .orElseThrow().getUpdatedBy());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void selectionAndCurrentEnvironmentAreIsolatedPerEnvironment() throws Exception {
        Project project = newProject("isolated");
        Environment envA = configuredEnvironment(project, "iso-env-a", "iso-key-a");
        Environment envB = configuredEnvironment(project, "iso-env-b", "iso-key-b");

        putSelection(project, envA.getId(), "a1");
        putSelection(project, envB.getId(), "b1", "b2");

        mockMvc.perform(get("/api/projects/" + project.getId() + "/selection")
                        .param("environmentId", String.valueOf(envA.getId())))
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(1))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("a1"));
        mockMvc.perform(get("/api/projects/" + project.getId() + "/selection")
                        .param("environmentId", String.valueOf(envB.getId())))
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(2))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("b1"));
        assertEquals(2, selectionRepository.findByProjectId(project.getId()).size(),
                "不同环境分别配置，不合并不删除");

        putCurrent(project, envB.getId());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context"))
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(envB.getId()))
                .andExpect(jsonPath("$.data.selection.environmentId").value(envB.getId()))
                .andExpect(jsonPath("$.data.selection.sourceBranches[0]").value("b1"));

        putCurrent(project, envA.getId());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context"))
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(envA.getId()))
                .andExpect(jsonPath("$.data.selection.sourceBranches[0]").value("a1"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void lastSuccessIsQueriedPerEnvironmentAndIgnoresOtherStatuses() throws Exception {
        Project project = newProject("lastsuccess");
        Environment envA = configuredEnvironment(project, "ls-env-a", "ls-key-a");
        Environment envB = configuredEnvironment(project, "ls-env-b", "ls-key-b");
        MergeTask successA = newTask(project, envA.getId(), "SUCCESS", "a1,a2",
                LocalDateTime.now().minusMinutes(5));
        MergeTask successB = newTask(project, envB.getId(), "SUCCESS", "b1",
                LocalDateTime.now().minusMinutes(3));
        newTask(project, envA.getId(), "FAILED", "failed-branch", LocalDateTime.now());

        MvcResult a = mockMvc.perform(get("/api/projects/" + project.getId() + "/last-success")
                        .param("environmentId", String.valueOf(envA.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.taskId").value(successA.getId()))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("a1"))
                .andExpect(jsonPath("$.data.sourceBranches[1]").value("a2"))
                .andReturn();
        assertNotNull(JsonPath.read(a.getResponse().getContentAsString(), "$.data.finishedAt"));

        mockMvc.perform(get("/api/projects/" + project.getId() + "/last-success")
                        .param("environmentId", String.valueOf(envB.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskId").value(successB.getId()))
                .andExpect(jsonPath("$.data.sourceBranches[0]").value("b1"));

        // 没有 SUCCESS 任务的环境返回空结构
        Environment envC = configuredEnvironment(project, "ls-env-c", "ls-key-c");
        mockMvc.perform(get("/api/projects/" + project.getId() + "/last-success")
                        .param("environmentId", String.valueOf(envC.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskId").value((Object) null))
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(0));

        putCurrent(project, envA.getId());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context"))
                .andExpect(jsonPath("$.data.lastSuccess.taskId").value(successA.getId()))
                .andExpect(jsonPath("$.data.lastSuccess.sourceBranches[0]").value("a1"));

        // 显式 environmentId 优先于当前指针：指针 envA，仍可查 envB 的目标分支与最近成功
        mockMvc.perform(get("/api/projects/" + project.getId() + "/deployment-context")
                        .param("environmentId", String.valueOf(envB.getId())))
                .andExpect(jsonPath("$.data.currentEnvironmentId").value(envB.getId()))
                .andExpect(jsonPath("$.data.lastSuccess.taskId").value(successB.getId()))
                .andExpect(jsonPath("$.data.lastTask.taskId").value(successB.getId()));

        // 旧接口保留兼容
        mockMvc.perform(get("/api/projects/" + project.getId() + "/last-selection"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void rejectsMoreThanTwentyBranchesAndInvalidEnvironment() throws Exception {
        Project project = newProject("invalid");
        Environment env = configuredEnvironment(project, "inv-env", "inv-key");
        Environment orphan = newEnvironment(project, "inv-orphan", "inv-orphan-key");

        List<String> twentyOne = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            twentyOne.add("branch-" + i);
        }
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(env.getId(), twentyOne.toArray(String[]::new))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(orphan.getId(), "a1")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/projects/" + project.getId() + "/current-environment")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(currentBody(orphan.getId())))
                .andExpect(status().isBadRequest());

        // 刚好 20 个允许；空选入允许（清空）
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(env.getId(),
                                twentyOne.subList(0, 20).toArray(String[]::new))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(20));
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(env.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceBranches.length()").value(0));

        assertFalse(stateRepository.findById(project.getId()).isPresent(),
                "失败/未设置不应写入当前环境");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void operatorsPreferSelectionUpdaterAndFallBackToTaskCreator() throws Exception {
        Project project = newProject("operators");
        Environment env = configuredEnvironment(project, "op-env", "op-key");
        newTask(project, env.getId(), "SUCCESS", "a1", LocalDateTime.now());

        // 选入人优先于任务创建人（由独立用户执行选入）
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(user("selector-user").roles("SUPER_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(env.getId(), "a1")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/projects/" + project.getId() + "/operators")
                        .param("environmentId", String.valueOf(env.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastSelector").value("selector-user"));
        putCurrent(project, env.getId());
        mockMvc.perform(get("/api/projects/" + project.getId() + "/operators"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastSelector").value("selector-user"));

        // 无选入记录回退任务创建人
        Project fallback = newProject("operators-fallback");
        Environment fallbackEnv = configuredEnvironment(fallback, "op-fb-env", "op-fb-key");
        newTask(fallback, fallbackEnv.getId(), "SUCCESS", "b1", LocalDateTime.now());
        mockMvc.perform(get("/api/projects/" + fallback.getId() + "/operators")
                        .param("environmentId", String.valueOf(fallbackEnv.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastSelector").value("task-creator"));
    }

    private void putSelection(Project project, Long envId, String... branches) throws Exception {
        mockMvc.perform(put("/api/projects/" + project.getId() + "/selection")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selectionBody(envId, branches)))
                .andExpect(status().isOk());
    }

    private void putCurrent(Project project, Long envId) throws Exception {
        mockMvc.perform(put("/api/projects/" + project.getId() + "/current-environment")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(currentBody(envId)))
                .andExpect(status().isOk());
    }

    private String currentBody(Long envId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("environmentId", envId);
        return objectMapper.writeValueAsString(body);
    }

    private String selectionBody(Long envId, String... branches) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("environmentId", envId);
        body.put("sourceBranches", List.of(branches));
        return objectMapper.writeValueAsString(body);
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

    private Environment newEnvironment(Project project, String name, String key) {
        Environment environment = new Environment();
        environment.setName(name + "-" + System.nanoTime());
        environment.setEnvKey(key + "-" + System.nanoTime());
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }

    private Environment configuredEnvironment(Project project, String name, String key) {
        Environment environment = newEnvironment(project, name, key);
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
        return environment;
    }

    private MergeTask newTask(Project project, Long envId, String status, String sourceBranches,
                              LocalDateTime finishedAt) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setEnvironmentId(envId);
        task.setStatus(status);
        task.setSourceBranches(sourceBranches);
        task.setCreatedByName("task-creator");
        task.setFinishedAt(finishedAt);
        task.setCreatedAt(LocalDateTime.now());
        return taskRepository.saveAndFlush(task);
    }
}
