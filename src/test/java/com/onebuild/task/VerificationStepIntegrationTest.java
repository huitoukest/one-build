package com.onebuild.task;

import com.jayway.jsonpath.JsonPath;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 部署后验证步骤：模式/自定义 Header 校验加密、单步测试、执行成功/失败/超时与步骤计数。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-verify/logs/one-build.log",
        "one-build.workspace.root=target/test-home-verify/workspace-root",
        "test.context=verify"})
@AutoConfigureMockMvc
class VerificationStepIntegrationTest {

    private static final Set<String> TERMINAL = Set.of(
            "MERGED", "SUCCESS", "FAILED", "TIMEOUT", "CONFLICT", "CANCELLED", "INTERRUPTED");

    static {
        try {
            Path home = Paths.get("target", "test-home-verify").toAbsolutePath().normalize();
            if (Files.exists(home)) {
                try (Stream<Path> walk = Files.walk(home)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            p.toFile().setWritable(true);
                            Files.deleteIfExists(p);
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
    private EnvironmentRepository environmentRepository;
    @Autowired
    private TriggerConfigRepository configRepository;
    @Autowired
    private TriggerStepRepository stepRepository;

    private GitCommandRunner runner;
    private Path repo;
    private HttpServer server;
    private AtomicInteger hits;
    private AtomicReference<String> seenToken;
    private AtomicReference<String> seenEnv;

    @BeforeEach
    void setUp() throws Exception {
        runner = new GitCommandRunner(props);
        repo = temp.resolve("src-" + System.nanoTime());
        Files.createDirectories(repo);
        git("init", "-b", "master", ".");
        git("config", "user.email", "it@local");
        git("config", "user.name", "it");
        Files.writeString(repo.resolve("build.txt"), "base\n");
        git("add", ".");
        git("commit", "-m", "base");
        git("checkout", "-b", "a1");
        Files.writeString(repo.resolve("build.txt"), "from-a1\n");
        git("commit", "-am", "a1");
        git("checkout", "master");
        hits = new AtomicInteger();
        seenToken = new AtomicReference<>();
        seenEnv = new AtomicReference<>();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void startServer(int failTimes, int successStatus, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/health", exchange -> {
            seenToken.set(exchange.getRequestHeaders().getFirst("X-Token"));
            seenEnv.set(exchange.getRequestHeaders().getFirst("X-Env"));
            int n = hits.incrementAndGet();
            byte[] data;
            int status;
            if (failTimes == Integer.MAX_VALUE || n <= failTimes) {
                status = 503;
                data = "starting".getBytes(StandardCharsets.UTF_8);
            } else {
                status = successStatus;
                data = body.getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, data.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/health";
    }

    private Project project(String name) {
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl(repo.toString());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.saveAndFlush(project);
    }

    private TriggerConfig config(Project project) {
        Environment env = new Environment();
        String suffix = String.valueOf(System.nanoTime());
        env.setName("verify-env-" + suffix);
        env.setEnvKey("verify-env-" + suffix);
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
        config.setOverallTimeoutSeconds(180);
        config.setDeleteBatchId(0L);
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        return configRepository.saveAndFlush(config);
    }

    private String verifyBody(String url, int timeoutSeconds, int intervalSeconds,
                              int expectedStatus, String expectedContent) {
        return "{\"name\":\"部署后验证\",\"stepCategory\":3,\"sortValue\":10,\"mode\":\"VERIFY_HTTP\","
                + "\"verify\":{\"url\":\"" + url + "\",\"method\":\"GET\","
                + "\"expectedStatus\":" + expectedStatus + ",\"expectedContent\":\"" + expectedContent + "\","
                + "\"delaySeconds\":0,\"timeoutSeconds\":" + timeoutSeconds + ","
                + "\"intervalSeconds\":" + intervalSeconds + ",\"requestTimeoutSeconds\":2,"
                + "\"headers\":[{\"key\":\"X-Token\",\"value\":\"s3cr3t\",\"secret\":true},"
                + "{\"key\":\"X-Env\",\"value\":\"test\",\"secret\":false}]}}";
    }

    private long addVerify(TriggerConfig config, String url, int timeoutSeconds, int intervalSeconds,
                           int expectedStatus, String expectedContent, String token)
            throws Exception {
        String body = verifyBody(url, timeoutSeconds, intervalSeconds, expectedStatus, expectedContent);
        if (token != null) {
            body = body.replace("\"value\":\"s3cr3t\"", "\"value\":\"" + token + "\"");
        }
        MvcResult res = mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("VERIFY_HTTP"))
                .andReturn();
        Number index = JsonPath.read(res.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.stepIndex");
        return index.longValue();
    }

    private void addPostStep(TriggerConfig config) throws Exception {
        String body = "{\"name\":\"结束前脚本\",\"stepCategory\":4,\"sortValue\":10,\"mode\":\"SCRIPT\","
                + "\"command\":\"echo POST_STEP\",\"shell\":\"auto\",\"workdir\":\".\"}";
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    private long trigger(Project project, TriggerConfig config) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/trigger-tasks").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + project.getId() + ",\"environmentId\":"
                                + config.getEnvironmentId() + ",\"sourceBranches\":[\"a1\"]}"))
                .andExpect(status().isOk()).andReturn();
        return ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")).longValue();
    }

    private MvcResult awaitTerminal(long taskId, String expected) throws Exception {
        for (int i = 0; i < 300; i++) {
            MvcResult result = mockMvc.perform(get("/api/tasks/" + taskId)).andReturn();
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            String status = JsonPath.read(body, "$.data.task.status");
            if (expected.equals(status)) {
                return result;
            }
            if (TERMINAL.contains(status)) {
                throw new AssertionError("unexpected terminal " + status + " body=" + body);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timeout waiting task " + taskId);
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void addVerifyStepValidatesEncryptsMasksAndSingleTestSendsHeaders() throws Exception {
        startServer(Integer.MAX_VALUE, 200, "OK");
        Project project = project("verify-api-" + System.nanoTime());
        TriggerConfig config = config(project);

        MvcResult created = mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(url(), 5, 1, 200, "OK")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("VERIFY_HTTP"))
                .andExpect(jsonPath("$.data.verify.url").value(url()))
                .andExpect(jsonPath("$.data.verify.headers[0].key").value("X-Token"))
                .andExpect(jsonPath("$.data.verify.headers[0].value").value("••••"))
                .andExpect(jsonPath("$.data.verify.headers[1].value").value("test"))
                .andReturn();
        int index = ((Number) JsonPath.read(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data.stepIndex")).intValue();
        TriggerStep stored = stepRepository.findByTriggerConfigIdAndStepIndexAndDeleteBatchId(
                config.getId(), index, 0L).orElseThrow();
        assertTrue(stored.getConfigJson().contains("enc:"), "敏感 header 必须加密存储");
        assertFalse(stored.getConfigJson().contains("s3cr3t"), "config_json 不得出现明文敏感值");

        // 编辑留空（••••）保留原敏感值
        String update = verifyBody(url(), 5, 1, 200, "OK").replace("\"s3cr3t\"", "\"••••\"");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/trigger-configs/" + config.getId() + "/steps/" + index)
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.verify.headers[0].value").value("••••"));

        // 单步测试：单次 GET 携带自定义 Header，不产生任务
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps/" + index + "/test")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.statusCode").value(503));
        assertEquals("s3cr3t", seenToken.get());
        assertEquals("test", seenEnv.get());
        assertEquals(1, hits.get());

        // 校验 400
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(url(), 5, 1, 200, "OK").replace("\"GET\"", "\"POST\"")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(url(), 5, 1, 200, "OK").replace("X-Token", "Host")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/trigger-configs/" + config.getId() + "/steps")
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(url(), 5, 1, 200, "OK").replace("\"stepCategory\":3",
                                "\"stepCategory\":1")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void verifyStepRetriesThenSucceedsAndCountsAsUnifiedStep() throws Exception {
        startServer(2, 200, "READY_OK");
        Project project = project("verify-success-" + System.nanoTime());
        TriggerConfig config = config(project);
        addVerify(config, url(), 5, 0, 200, "READY_OK", "s3cr3t");
        long taskId = trigger(project, config);
        MvcResult done = awaitTerminal(taskId, "SUCCESS");
        String body = done.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("SUCCESS", JsonPath.read(body, "$.data.task.lastVerifyStatus"));
        assertEquals(3, ((Number) JsonPath.read(body, "$.data.task.verifyAttempts")).intValue());
        assertEquals(3, ((Number) JsonPath.read(body, "$.data.task.stepTotal")).intValue());
        assertEquals(3, hits.get(), "应重试 2 次失败后第 3 次成功");
        assertEquals("s3cr3t", seenToken.get());
        List<Map<String, Object>> steps = JsonPath.read(body, "$.data.steps");
        Map<String, Object> verifyStep = steps.stream()
                .filter(s -> Boolean.TRUE.equals(s.get("verify")))
                .findFirst().orElseThrow();
        assertEquals("SUCCESS", verifyStep.get("status"));
        assertEquals(Boolean.TRUE, verifyStep.get("verify"));
        assertEquals(3, ((Number) verifyStep.get("attempts")).intValue());
        assertEquals(200, ((Number) verifyStep.get("lastStatusCode")).intValue());
        assertTrue(String.valueOf(verifyStep.get("lastBodyExcerpt")).contains("HTTP 200"));
        MvcResult logs = mockMvc.perform(get("/api/tasks/" + taskId + "/logs")).andReturn();
        String logBody = logs.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(logBody.contains("s3cr3t"), "日志不得输出请求头值");
        assertTrue(logBody.contains("验证尝试 #3"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void verifyStepNonMatchingFailsAndSkipsRemaining() throws Exception {
        startServer(Integer.MAX_VALUE, 200, "NOT_READY");
        Project project = project("verify-fail-" + System.nanoTime());
        TriggerConfig config = config(project);
        addVerify(config, url(), 1, 0, 200, "READY_OK", "s3cr3t");
        addPostStep(config);
        long taskId = trigger(project, config);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        String body = done.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("VERIFY", JsonPath.read(body, "$.data.task.failedStage"));
        assertEquals("FAILED", JsonPath.read(body, "$.data.task.lastVerifyStatus"));
        assertTrue(((String) JsonPath.read(body, "$.data.task.errorMsg")).contains("非期望数据"));
        List<Map<String, Object>> steps = JsonPath.read(body, "$.data.steps");
        Map<String, Object> verifyStep = steps.stream()
                .filter(s -> Boolean.TRUE.equals(s.get("verify")))
                .findFirst().orElseThrow();
        assertEquals(((Number) verifyStep.get("stepIndex")).intValue(),
                ((Number) JsonPath.read(body, "$.data.task.failedStepIndex")).intValue());
        Map<String, Object> post = steps.stream()
                .filter(s -> ((Number) s.get("stepCategory")).intValue() == 4)
                .findFirst().orElseThrow();
        assertEquals("SKIPPED", post.get("status"));
        assertEquals("FAILED", verifyStep.get("status"));
        assertEquals(503, ((Number) verifyStep.get("lastStatusCode")).intValue());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void verifyStepNoResponseTimesOut() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        Project project = project("verify-timeout-" + System.nanoTime());
        TriggerConfig config = config(project);
        addVerify(config, "http://127.0.0.1:" + unusedPort + "/health",
                1, 0, 200, "OK", "s3cr3t");
        long taskId = trigger(project, config);
        MvcResult done = awaitTerminal(taskId, "TIMEOUT");
        String body = done.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("VERIFY", JsonPath.read(body, "$.data.task.failedStage"));
        assertEquals("TIMEOUT", JsonPath.read(body, "$.data.task.lastVerifyStatus"));
        List<Map<String, Object>> steps = JsonPath.read(body, "$.data.steps");
        Map<String, Object> verifyStep = steps.stream()
                .filter(s -> Boolean.TRUE.equals(s.get("verify")))
                .findFirst().orElseThrow();
        assertEquals(((Number) verifyStep.get("stepIndex")).intValue(),
                ((Number) JsonPath.read(body, "$.data.task.failedStepIndex")).intValue());
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void verifySecretHeaderEchoedInResponseIsScrubbedFromLogsAndTestResult() throws Exception {
        startServer(0, 200, "NO_MATCH s3cr3t");
        Project project = project("verify-scrub-" + System.nanoTime());
        TriggerConfig config = config(project);
        long configIndex = addVerify(config, url(), 1, 0, 200, "EXPECTED_X", "s3cr3t");

        MvcResult testResult = mockMvc.perform(post(
                        "/api/trigger-configs/" + config.getId() + "/steps/" + configIndex + "/test")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false))
                .andReturn();
        String testBody = testResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(testBody.contains("s3cr3t"), "单步测试响应不得回显敏感 Header 原值");

        long taskId = trigger(project, config);
        MvcResult done = awaitTerminal(taskId, "FAILED");
        String body = done.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("VERIFY", JsonPath.read(body, "$.data.task.failedStage"));
        assertFalse(body.contains("s3cr3t"), "任务详情/错误/步骤摘要不得回显敏感 Header 原值");
        MvcResult logs = mockMvc.perform(get("/api/tasks/" + taskId + "/logs")).andReturn();
        String logBody = logs.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(logBody.contains("s3cr3t"), "任务日志不得回显敏感 Header 原值");
    }

    private void git(String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        GitResult r = runner.run(repo, "it:" + repo, cmd);
        if (!r.ok()) {
            throw new IllegalStateException("git failed: " + r.output());
        }
    }
}
