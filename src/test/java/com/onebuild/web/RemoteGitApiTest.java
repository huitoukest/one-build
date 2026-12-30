package com.onebuild.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onebuild.git.support.GitSmartHttpTestServer;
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
import java.util.Comparator;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 远程项目/凭证 MockMvc 契约：create/update/validate 扩展与凭证测试（本地夹具）。 */
@SpringBootTest(properties = {
        "one-build.home=target/test-home-remote",
        "logging.file.name=target/test-home-remote/logs/one-build.log",
        "one-build.workspace.root=target/test-home-remote/workspace-root",
        "test.context=remote-git"})
@AutoConfigureMockMvc
class RemoteGitApiTest {

    private static final String TOKEN = "tok-RemoteApi-5544";
    private static final String WRONG = "wrong-RemoteApi-3322";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Path HOME = Paths.get("target", "test-home-remote").toAbsolutePath().normalize();
    private static final GitSmartHttpTestServer SERVER;

    static {
        try {
            deleteRecursively(HOME);
            Files.createDirectories(HOME);
            Path root = HOME.resolve("http-root");
            Files.createDirectories(root);
            Path work = HOME.resolve("src-work");
            Files.createDirectories(work);
            git(work, "init", "-b", "master", ".");
            git(work, "config", "user.email", "test@local");
            git(work, "config", "user.name", "test");
            Files.writeString(work.resolve("f.txt"), "base\n");
            git(work, "add", ".");
            git(work, "commit", "-m", "base");
            git(work, "checkout", "-b", "a1");
            Files.writeString(work.resolve("f.txt"), "a1\n");
            git(work, "commit", "-am", "a1");
            git(work, "checkout", "master");
            git(null, "clone", "--bare", work.toString(), root.resolve("repo.git").toString());
            git(root.resolve("repo.git"), "config", "http.receivepack", "true");
            SERVER = new GitSmartHttpTestServer(root, "oauth2", TOKEN);
            Runtime.getRuntime().addShutdownHook(new Thread(SERVER::close));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void remoteProjectCreateUpdateValidateAndNoDeferNotice() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        long credentialId = createCredential("api-cred-" + suffix, TOKEN);
        String url = freshRepoUrl();

        mockMvc.perform(post("/api/projects/validate").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validateBody(url, "GIT_HTTP", credentialId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.message", not(containsString("顺延"))));

        String created = mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(projectBody("api-proj-" + suffix, url, "GIT_HTTP", credentialId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repoType").value("GIT_HTTP"))
                .andExpect(jsonPath("$.data.message").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        long projectId = id(created);

        mockMvc.perform(put("/api/projects/" + projectId).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(projectBody("api-proj-" + suffix, url, "GIT_HTTP", credentialId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repoType").value("GIT_HTTP"));
        mockMvc.perform(get("/api/projects/" + projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repoType").value("GIT_HTTP"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void validationFailuresReturn400WithoutLeakingOrPersisting() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        long wrongCredential = createCredential("wrong-cred-" + suffix, WRONG);
        String url = freshRepoUrl();

        mockMvc.perform(post("/api/projects/validate").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validateBody(url, "GIT_HTTP", wrongCredential)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", not(containsString(WRONG))));

        mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(projectBody("bad-proj-" + suffix, url, "GIT_HTTP", wrongCredential)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/projects/validate").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validateBody("file:///not/exist/" + suffix, "GIT_HTTP", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("http")));

        long tokenCredential = createCredential("ssh-mismatch-" + suffix, TOKEN);
        mockMvc.perform(post("/api/projects/validate").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validateBody("git@127.0.0.1:repo.git", "GIT_SSH", tokenCredential)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("SSH_KEY")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void credentialTestUsesReferencedProjectAndExplicitBody() throws Exception {
        String suffix = String.valueOf(System.nanoTime());
        long credentialId = createCredential("test-cred-" + suffix, TOKEN);
        String url = freshRepoUrl();
        String created = mockMvc.perform(post("/api/projects").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(projectBody("test-proj-" + suffix, url, "GIT_HTTP", credentialId)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        id(created);

        // 无 body：自动取引用项目上下文，远端成功。
        mockMvc.perform(post("/api/credentials/" + credentialId + "/test").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message", containsString("成功")));
        // 显式 body：远端成功。
        mockMvc.perform(post("/api/credentials/" + credentialId + "/test").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + url + "\",\"repoType\":\"GIT_HTTP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message", containsString("成功")));
        String list = mockMvc.perform(get("/api/credentials"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        boolean tested = false;
        for (JsonNode node : MAPPER.readTree(list).path("data")) {
            if (node.path("id").asLong() == credentialId) {
                tested = node.path("lastTestResult").asText().contains("成功");
            }
        }
        org.junit.jupiter.api.Assertions.assertTrue(tested, "lastTestResult 应回写成功结果");

        long wrongId = createCredential("wrong-test-" + suffix, WRONG);
        mockMvc.perform(post("/api/credentials/" + wrongId + "/test").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"" + url + "\",\"repoType\":\"GIT_HTTP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message", containsString("失效")))
                .andExpect(jsonPath("$.data.message", not(containsString(WRONG))));

        // 无引用项目：回退本地校验，保留旧文案。
        long localId = createCredential("local-only-" + suffix, TOKEN);
        mockMvc.perform(post("/api/credentials/" + localId + "/test").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message", containsString("可解密")));
    }

    private long createCredential(String name, String secret) throws Exception {
        String body = "{\"name\":\"" + name + "\",\"authType\":\"TOKEN\",\"username\":null,\"secret\":\""
                + secret + "\"}";
        String response = mockMvc.perform(post("/api/credentials").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return id(response);
    }

    private static String projectBody(String name, String url, String type, long credentialId) {
        return "{\"name\":\"" + name + "\",\"repoUrl\":\"" + url.replace("\\", "\\\\")
                + "\",\"repoType\":\"" + type + "\",\"credentialId\":" + credentialId
                + ",\"baseBranch\":\"master\"}";
    }

    private static String validateBody(String url, String type, Long credentialId) {
        return "{\"repoUrl\":\"" + url.replace("\\", "\\\\") + "\",\"repoType\":\"" + type
                + "\",\"credentialId\":" + (credentialId == null ? "null" : credentialId) + "}";
    }

    private static long id(String json) throws Exception {
        JsonNode node = MAPPER.readTree(json);
        return node.path("data").path("id").asLong();
    }

    /** 每个用例使用唯一仓库地址，避免 repo_url 唯一约束跨用例冲突。 */
    private static String freshRepoUrl() throws Exception {
        String name = "repo-" + System.nanoTime();
        Path bare = HOME.resolve("http-root").resolve(name + ".git");
        git(null, "clone", "--bare", HOME.resolve("src-work").toString(), bare.toString());
        git(bare, "config", "http.receivepack", "true");
        return SERVER.repoUrl(name);
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(command);
        if (dir != null) {
            pb.directory(dir.toFile());
        }
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + output);
        }
    }

    private static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                path.toFile().setWritable(true);
                Files.deleteIfExists(path);
            }
        }
    }
}
