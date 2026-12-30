package com.onebuild.task;

import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "logging.file.name=target/test-home-taskresult/logs/one-build.log",
        "test.context=taskresult"})
@AutoConfigureMockMvc
class TaskResultQueryTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-taskresult").toAbsolutePath().normalize();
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
    private ProjectRepository projectRepository;
    @Autowired
    private EnvironmentRepository environmentRepository;
    @Autowired
    private MergeTaskRepository taskRepository;

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void resultGroupsStatusesAndStatusTakesPriority() throws Exception {
        long suffix = System.nanoTime();
        Project project = newProject(suffix);
        Environment environment = newEnvironment(suffix);
        LocalDateTime base = LocalDateTime.now().minusMinutes(30);
        int i = 0;
        for (String status : new String[]{
                "PENDING", "MERGING", "MERGED", "SUCCESS",
                "FAILED", "TIMEOUT", "CONFLICT", "INTERRUPTED", "CANCELLED"}) {
            newTask(project, environment, status, base.plusSeconds(i++));
        }

        String baseUrl = "/api/tasks?projectId=" + project.getId();
        mockMvc.perform(get(baseUrl + "&result=RUNNING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(3));
        mockMvc.perform(get(baseUrl + "&result=SUCCESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));
        mockMvc.perform(get(baseUrl + "&result=FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(4));
        mockMvc.perform(get(baseUrl + "&result=CANCELLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));

        mockMvc.perform(get(baseUrl + "&status=SUCCESS&result=FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].status").value("SUCCESS"));

        mockMvc.perform(get(baseUrl + "&result=SUCCESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].environmentName").value(environment.getName()));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void unknownResultReturnsEmptyPage() throws Exception {
        Project project = newProject(System.nanoTime());
        newTask(project, null, "SUCCESS", LocalDateTime.now());

        mockMvc.perform(get("/api/tasks?projectId=" + project.getId() + "&result=UNKNOWN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items[0].environmentName").doesNotExist());
    }

    private Project newProject(long suffix) {
        Project project = new Project();
        project.setName("result-proj-" + suffix);
        project.setRepoUrl("file:///not/exist/result-proj-" + suffix);
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private Environment newEnvironment(long suffix) {
        Environment environment = new Environment();
        environment.setName("result-env-" + suffix);
        environment.setEnvKey("result-key-" + suffix);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }

    private void newTask(Project project, Environment environment, String status, LocalDateTime time) {
        MergeTask task = new MergeTask();
        task.setTaskType("TRIGGER");
        task.setProjectId(project.getId());
        task.setEnvironmentId(environment == null ? null : environment.getId());
        task.setBaseBranch("master");
        task.setSourceBranches("a1");
        task.setStatus(status);
        task.setStepTotal(0);
        task.setStepCurrent(0);
        task.setCreatedBy(0L);
        task.setCreatedByName("admin");
        task.setCreatedAt(time);
        task.setStartedAt(time);
        task.setFinishedAt(time);
        taskRepository.saveAndFlush(task);
    }
}
