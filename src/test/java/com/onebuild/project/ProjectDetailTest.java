package com.onebuild.project;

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
        "logging.file.name=target/test-home-projectdetail/logs/one-build.log",
        "test.context=projectdetail"})
@AutoConfigureMockMvc
class ProjectDetailTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-projectdetail").toAbsolutePath().normalize();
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

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void detailReturnsProjectView() throws Exception {
        long suffix = System.nanoTime();
        Project project = new Project();
        project.setName("detail-" + suffix);
        project.setRepoUrl("file:///not/exist/detail-" + suffix);
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projectRepository.saveAndFlush(project);

        mockMvc.perform(get("/api/projects/" + project.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(project.getId()))
                .andExpect(jsonPath("$.data.name").value(project.getName()))
                .andExpect(jsonPath("$.data.repoUrl").value(project.getRepoUrl()))
                .andExpect(jsonPath("$.data.baseBranch").value("master"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.busy").value(false));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void missingProjectReturns404() throws Exception {
        mockMvc.perform(get("/api/projects/999999999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }
}
