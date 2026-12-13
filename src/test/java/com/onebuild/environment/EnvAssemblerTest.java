package com.onebuild.environment;

import com.onebuild.project.Project;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EnvAssemblerTest {

    private final EnvAssembler assembler = new EnvAssembler();

    private Project project() {
        Project project = new Project();
        project.setName("demo");
        project.setRepoUrl("file:///repo");
        project.setBaseBranch("master");
        return project;
    }

    @Test
    void personalEnvOverridesEnvironmentDefault() {
        Environment environment = new Environment();
        environment.setName("测试环境");
        environment.setEnvKey("test1");
        environment.setEnvJson("{\"A\":\"env\",\"B\":\"env\",\"C\":\"env\"}");
        Map<String, String> personal = new LinkedHashMap<>();
        personal.put("A", "personal");
        personal.put("B", "personal");

        Map<String, String> result = assembler.assemble(project(), environment, personal,
                "auto_merge/a1_x", "a1", 1L, Paths.get("/ws"), "sha", "2");

        assertEquals("personal", result.get("A"));
        assertEquals("personal", result.get("B"));
        assertEquals("env", result.get("C"));
    }

    @Test
    void personalEnvOverridesInjectedEnvKey() {
        Environment environment = new Environment();
        environment.setEnvKey("test1");
        environment.setEnvJson("{}");

        Map<String, String> result = assembler.assemble(project(), environment, Map.of("env", "personal"),
                null, "", 1L, Paths.get("/ws"), "", "1");

        assertEquals("personal", result.get("env"));
    }

    @Test
    void obVariablesWinOverPersonal() {
        Environment environment = new Environment();
        environment.setName("测试环境");
        environment.setEnvKey("test1");
        environment.setEnvJson("{}");

        Map<String, String> personal = new LinkedHashMap<>();
        personal.put("OB_PROJECT", "personal");
        personal.put("OB_TASK_ID", "777");
        Map<String, String> result = assembler.assemble(project(), environment, personal,
                "auto_merge/a1_x", "a1", 9L, Paths.get("/ws"), "sha", "1");

        assertEquals("demo", result.get("OB_PROJECT"));
        assertEquals("9", result.get("OB_TASK_ID"));
    }

    @Test
    void injectsEnvKeyAndBuiltIns() {
        Environment environment = new Environment();
        environment.setName("测试环境");
        environment.setEnvKey("test1");
        environment.setEnvJson("{}");

        Map<String, String> result = assembler.assemble(project(), environment, Map.of(),
                "auto_merge/a1_x", "a1", 9L, Paths.get("/ws"), "sha", "1");

        assertEquals("test1", result.get("env"));
        assertEquals("测试环境", result.get("OB_ENV"));
        assertEquals("demo", result.get("OB_PROJECT"));
        assertEquals("auto_merge/a1_x", result.get("OB_AUTO_BRANCH"));
        assertEquals("9", result.get("OB_TASK_ID"));
        assertEquals("", result.get("OB_TARGET_HOST"));
        assertEquals("22", result.get("OB_TARGET_PORT"));
        assertEquals("", result.get("OB_TARGET_USER"));
        assertEquals("", result.get("OB_KNOWN_HOSTS"));
        assertEquals("", result.get("OB_SSH_KEY_PATH"));
    }

    @Test
    void injectsObTargetKeysFromEnvironment() {
        Environment environment = new Environment();
        environment.setName("远程环境");
        environment.setEnvKey("remote");
        environment.setEnvJson("{}");
        environment.setTargetHost("deploy.example.com");
        environment.setTargetPort(2222);
        environment.setTargetUser("deployer");
        environment.setKnownHostsPolicy("accept-new");

        Map<String, String> result = assembler.assemble(project(), environment, Map.of(),
                "auto_merge/a1_x", "a1", 1L, Paths.get("/ws"), "sha", "1");

        assertEquals("deploy.example.com", result.get("OB_TARGET_HOST"));
        assertEquals("2222", result.get("OB_TARGET_PORT"));
        assertEquals("deployer", result.get("OB_TARGET_USER"));
        assertEquals("accept-new", result.get("OB_KNOWN_HOSTS"));
        assertEquals("", result.get("OB_SSH_KEY_PATH"));
    }

    @Test
    void environmentDefaultWinsOverInjectedEnv() {
        Environment environment = new Environment();
        environment.setName("测试环境");
        environment.setEnvKey("test1");
        environment.setEnvJson("{\"env\":\"custom\"}");

        Map<String, String> result = assembler.assemble(project(), environment, Map.of(),
                null, "", 1L, Paths.get("/ws"), "", "1");

        assertEquals("custom", result.get("env"));
    }
}
