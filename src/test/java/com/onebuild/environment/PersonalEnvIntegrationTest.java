package com.onebuild.environment;

import com.onebuild.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "logging.file.name=target/test-home-personalenv/logs/one-build.log",
        "one-build.workspace.root=target/test-home-personalenv/workspace-root",
        "test.context=personalenv"})
@AutoConfigureMockMvc
class PersonalEnvIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-personalenv").toAbsolutePath().normalize();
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
    private EnvironmentRepository environmentRepository;
    @Autowired
    private UserEnvironmentEnvRepository userEnvRepository;
    @Autowired
    private PersonalEnvService personalEnvService;

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void freshEnvironmentReturnsEmptyPersonalEnv() throws Exception {
        Environment environment = newEnvironment("pe-empty", "pe-key-empty");

        mockMvc.perform(get("/api/environments/" + environment.getId() + "/personal-env"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.environmentId").value(environment.getId()))
                .andExpect(jsonPath("$.data.env").isEmpty());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void saveThenReadWithLastWriteWins() throws Exception {
        Environment environment = newEnvironment("pe-rw", "pe-key-rw");
        String url = "/api/environments/" + environment.getId() + "/personal-env";

        mockMvc.perform(put(url).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"env\":{\"A\":\"1\",\"B\":\"2\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.env.A").value("1"))
                .andExpect(jsonPath("$.data.env.B").value("2"));

        mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.env.A").value("1"))
                .andExpect(jsonPath("$.data.env.B").value("2"));

        mockMvc.perform(put(url).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"env\":{\"A\":\"3\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.env.A").value("3"));

        mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.env.A").value("3"))
                .andExpect(jsonPath("$.data.env.B").doesNotExist());

        UserEnvironmentEnv row = userEnvRepository
                .findByUsernameAndEnvironmentId("admin", environment.getId()).orElseThrow();
        assertTrue(row.getEnvJson().contains("\"A\":\"3\""));
        assertEquals(1, userEnvRepository.findAll().stream()
                .filter(r -> r.getUsername().equals("admin")
                        && r.getEnvironmentId().equals(environment.getId())).count());
        assertTrue(personalEnvService.loadForUser("other", environment.getId()).isEmpty(),
                "个人变量按用户隔离");
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void invalidKeyIsRejected() throws Exception {
        Environment environment = newEnvironment("pe-invalid", "pe-key-invalid");
        String url = "/api/environments/" + environment.getId() + "/personal-env";

        mockMvc.perform(put(url).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"env\":{\"1BAD\":\"x\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        assertTrue(userEnvRepository
                .findByUsernameAndEnvironmentId("admin", environment.getId()).isEmpty());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void missingEnvironmentReturns404() throws Exception {
        mockMvc.perform(get("/api/environments/999999999/personal-env"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        ApiException error = org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> personalEnvService.get(999999999L));
        assertEquals("NOT_FOUND", error.getCode());
    }

    private Environment newEnvironment(String name, String key) {
        long suffix = System.nanoTime();
        Environment environment = new Environment();
        environment.setName(name + "-" + suffix);
        environment.setEnvKey(key + "-" + suffix);
        environment.setEnvJson("{}");
        environment.setSortNo(0);
        environment.setEnabled(true);
        environment.setDeleteBatchId(0L);
        environment.setCreatedAt(LocalDateTime.now());
        environment.setUpdatedAt(LocalDateTime.now());
        return environmentRepository.saveAndFlush(environment);
    }
}
