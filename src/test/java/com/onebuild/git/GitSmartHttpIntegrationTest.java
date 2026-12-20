package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.credential.CredentialService;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.support.GitSmartHttpTestServer;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitSmartHttpIntegrationTest {

    private static final String TOKEN = "tok-Secret-9988";
    private static final String WRONG_TOKEN = "wrong-Token-7766";

    @TempDir
    Path temp;

    private AppProperties props;
    private CryptoService crypto;
    private CredentialRepository credentials;
    private GitAuthProvider provider;
    private GitSmartHttpTestServer server;
    private GitService gitService;
    private MergeService mergeService;
    private WorkspaceService workspaceService;
    private Project project;
    private String repoUrl;

    @BeforeEach
    void setUp() throws Exception {
        props = new AppProperties();
        Path home = temp.resolve("home");
        props.setHome(home.toString());
        props.getWorkspace().setRoot(temp.resolve("workspace-root").toString());
        props.getSecurity().setMasterKey("unit-test-master-key");
        crypto = new CryptoService(props);
        credentials = mock(CredentialRepository.class);
        provider = new GitAuthProvider(props, credentials, crypto);
        GitCommandRunner runner = new GitCommandRunner(props);
        gitService = new GitService(props, runner, provider);
        mergeService = new MergeService(props, runner, gitService, provider);
        workspaceService = new WorkspaceService(gitService, runner, provider);

        Path source = temp.resolve("source.git");
        createSourceBare(source);

        Path root = temp.resolve("http-root");
        Files.createDirectories(root);
        git(null, "clone", "--bare", source.toString(), root.resolve("repo.git").toString());
        git(root.resolve("repo.git"), "config", "http.receivepack", "true");
        git(root.resolve("repo.git"), "config", "receive.advertisePushOptions", "true");

        server = new GitSmartHttpTestServer(root, "oauth2", TOKEN);
        repoUrl = server.repoUrl("repo");

        stubToken(1L, null, TOKEN);
        stubToken(2L, null, WRONG_TOKEN);
        project = project(1L, repoUrl);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void tokenAuthListsBranchesAndPushesNonForceMerge() throws Exception {
        List<BranchInfo> branches = gitService.listBranches(project);
        assertTrue(branches.stream().anyMatch(b -> b.name().equals("a1")), branches.toString());

        String target = "auto_merge/http_a1_a2";
        MergeOutcome outcome = mergeService.merge(201L, project, List.of("a1", "a2"), target);
        assertEquals(MergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());
        assertFalse(outcome.log().contains("--force"), outcome.log());

        // AUTO2 只落本地 bare 缓存；AUTO3 普通 push 到远端（禁 force）
        GitResult pushed = mergeService.pushRemote(201L, project, target, null, 0L);
        assertEquals(0, pushed.exitCode(), pushed.output());
        assertFalse(pushed.output().contains("--force"), pushed.output());
        String refs = gitService.lsRemote(repoUrl, "GIT_HTTP", 1L);
        assertTrue(refs.contains("refs/heads/" + target), refs);
    }

    @Test
    void wrongCredentialAndAnonymousAreRejectedAndScrubbed() {
        ApiException wrong = assertThrows(ApiException.class,
                () -> gitService.lsRemote(repoUrl, "GIT_HTTP", 2L));
        assertFalse(wrong.getMessage().contains(WRONG_TOKEN), wrong.getMessage());
        assertTrue(wrong.getMessage().contains("认证失败") || wrong.getMessage().contains("仓库连接失败"),
                wrong.getMessage());

        ApiException anonymous = assertThrows(ApiException.class,
                () -> gitService.lsRemote(repoUrl, "GIT_HTTP", null));
        assertFalse(anonymous.getMessage().contains(TOKEN), anonymous.getMessage());
    }

    @Test
    void workspacePrepareUsesAuthenticatedClone() throws Exception {
        Path workspace = workspaceService.prepare(project, "master");
        assertTrue(Files.exists(workspace.resolve(".git")));
    }

    @Test
    void credentialTestRemoteSuccessAndFailure() throws Exception {
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findByCredentialIdAndDeletedAtIsNull(1L)).thenReturn(List.of(project));
        CredentialService service = new CredentialService(credentials, crypto, projects,
                mock(EnvironmentRepository.class), gitService);

        Map<String, Object> ok = service.test(1L, repoUrl, "GIT_HTTP");
        assertTrue(String.valueOf(ok.get("message")).contains("成功"), String.valueOf(ok));
        Credential credential = credentials.findById(1L).orElseThrow();
        assertNotNull(credential.getLastTestedAt());
        assertNotNull(credential.getLastTestResult());
        assertTrue(credential.getLastTestResult().contains("成功"));

        Map<String, Object> bad = service.test(2L, repoUrl, "GIT_HTTP");
        assertTrue(String.valueOf(bad.get("message")).contains("失效"), String.valueOf(bad));
        assertFalse(String.valueOf(bad.get("message")).contains(WRONG_TOKEN), String.valueOf(bad));
    }

    @Test
    void conflictPreservesMergedPrefixLocallyAndRemotely() throws Exception {
        String target = "auto_merge/http_a1_b1";
        MergeOutcome outcome = mergeService.merge(202L, project, List.of("a1", "b1"), target);
        assertEquals(MergeOutcome.Outcome.CONFLICT, outcome.outcome(), outcome.log());
        assertTrue(outcome.conflictFiles().contains("HelloWorld.java"), outcome.log());
        assertEquals("b1", outcome.conflictBranch(), outcome.log());
        assertNotNull(outcome.autoCommitSha(), outcome.log());
        assertFalse(outcome.log().contains("--force"), outcome.log());
        assertTrue(outcome.log().contains("[PARTIAL] 远端目标分支已更新至冲突分支前版本"), outcome.log());

        String refs = gitService.lsRemote(repoUrl, "GIT_HTTP", 1L);
        String a1Sha = refSha(refs, "refs/heads/a1");
        String b1Sha = refSha(refs, "refs/heads/b1");
        String targetSha = refSha(refs, "refs/heads/" + target);
        assertNotNull(a1Sha, refs);
        assertNotNull(b1Sha, refs);
        assertNotNull(targetSha, "冲突时远端目标分支应保留已合入状态: " + refs);
        assertEquals(outcome.autoCommitSha(), targetSha, "远端目标分支应停在冲突分支之前");

        Path bare = gitService.barePath(project.getId());
        assertEquals(outcome.autoCommitSha(),
                gitOutput(bare, "rev-parse", "refs/one-build/targets/" + target),
                "本地 bare 缓存应保留同一冲突前已合并状态");
        assertEquals(0, gitExit(bare, "merge-base", "--is-ancestor", a1Sha, targetSha),
                "目标分支应包含此前已合入的 a1");
        assertTrue(gitExit(bare, "merge-base", "--is-ancestor", b1Sha, targetSha) != 0,
                "目标分支不应包含冲突分支 b1");
    }

    @Test
    void conflictWithAutoPushDisabledKeepsPartialLocalOnly() throws Exception {
        project.setAutoPush(false);
        String target = "auto_merge/http_a1_b1_off";
        MergeOutcome outcome = mergeService.merge(204L, project, List.of("a1", "b1"), target);
        assertEquals(MergeOutcome.Outcome.CONFLICT, outcome.outcome(), outcome.log());
        assertEquals("b1", outcome.conflictBranch(), outcome.log());
        assertNotNull(outcome.autoCommitSha(), outcome.log());

        String refs = gitService.lsRemote(repoUrl, "GIT_HTTP", 1L);
        assertTrue(refSha(refs, "refs/heads/" + target) == null,
                "autoPush=false 时冲突不应推送远端目标分支: " + refs);
        Path bare = gitService.barePath(project.getId());
        assertEquals(outcome.autoCommitSha(),
                gitOutput(bare, "rev-parse", "refs/one-build/targets/" + target),
                "autoPush=false 时冲突前状态仍应写入本地 bare 缓存");
    }

    private String refSha(String refs, String fullRef) {
        for (String line : refs.split("\n")) {
            String[] parts = line.split("\t");
            if (parts.length == 2 && fullRef.equals(parts[1].trim())) {
                return parts[0].trim();
            }
        }
        return null;
    }

    private String gitOutput(Path dir, String... args) {
        GitResult result = runGit(dir, args);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
        return result.output().strip();
    }

    private int gitExit(Path dir, String... args) {
        return runGit(dir, args).exitCode();
    }

    private GitResult runGit(Path dir, String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        return new GitCommandRunner(props).run(dir, "check:" + dir, command);
    }

    @Test
    void pushOptionPresentAndForceNeverUsed() throws Exception {
        props.getGit().setPushOption("ci.skip");
        RecordingRunner runner = new RecordingRunner(props);
        MergeService service = new MergeService(props, runner, gitService, provider);
        String target = "auto_merge/http_push_option";

        MergeOutcome outcome = service.mergeLocal(203L, project, List.of("a1"), target);
        assertEquals(MergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());
        GitResult pushed = service.pushRemote(203L, project, target, null, 0L);
        assertEquals(0, pushed.exitCode(), pushed.output());
        boolean hasOption = runner.commands.stream().anyMatch(cmd -> {
            for (int i = 0; i < cmd.length - 1; i++) {
                if ("-o".equals(cmd[i]) && "ci.skip".equals(cmd[i + 1])) {
                    return true;
                }
            }
            return false;
        });
        assertTrue(hasOption, "push 命令应包含 -o ci.skip: " + runner.commands);
        for (String[] cmd : runner.commands) {
            for (String arg : cmd) {
                assertFalse("--force".equals(arg) || "-f".equals(arg), "禁止 force push: " + Arrays.toString(cmd));
            }
        }
    }

    private void createSourceBare(Path repo) throws Exception {
        Path work = temp.resolve("work");
        Files.createDirectories(work);
        git(work, "init", "-b", "master", ".");
        git(work, "config", "user.email", "test@local");
        git(work, "config", "user.name", "test");
        Files.writeString(work.resolve("HelloWorld.java"), baseSource());
        git(work, "add", ".");
        git(work, "commit", "-m", "base");
        git(work, "checkout", "-b", "a1");
        Files.writeString(work.resolve("HelloWorld.java"),
                baseSource().replace("return \"Hello, World!\";", "return \"Hello from a1!\";"));
        git(work, "commit", "-am", "a1");
        git(work, "checkout", "master");
        git(work, "checkout", "-b", "a2");
        Files.writeString(work.resolve("HelloWorld.java"),
                baseSource().replace("return \"\";", "return \" (a2)\";"));
        git(work, "commit", "-am", "a2");
        git(work, "checkout", "master");
        git(work, "checkout", "-b", "b1");
        Files.writeString(work.resolve("HelloWorld.java"), baseSource()
                .replace("return \"Hello, World!\";", "return \"Hello from b1!\";")
                .replace("return \"\";", "return \" (b1)\";"));
        git(work, "commit", "-am", "b1");
        git(work, "checkout", "master");
        git(null, "clone", "--bare", work.toString(), repo.toString());
    }

    private void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        GitResult result = new GitCommandRunner(props).run(dir, "fixture:" + dir, command);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
    }

    private void stubToken(Long id, String username, String plain) {
        Credential credential = new Credential();
        credential.setId(id);
        credential.setName("cred-" + id);
        credential.setAuthType("TOKEN");
        credential.setUsername(username);
        credential.setSecretCipher(crypto.encrypt(plain));
        when(credentials.findById(id)).thenReturn(Optional.of(credential));
    }

    private static Project project(Long id, String url) {
        Project project = new Project();
        project.setId(id);
        project.setName("http-project");
        project.setRepoUrl(url);
        project.setRepoType("GIT_HTTP");
        project.setCredentialId(1L);
        project.setBaseBranch("master");
        return project;
    }

    private static String baseSource() {
        return "public class HelloWorld {\n"
                + "    static String greeting() {\n"
                + "        return \"Hello, World!\";\n"
                + "    }\n"
                + "\n"
                + "    static String suffix() {\n"
                + "        return \"\";\n"
                + "    }\n"
                + "}\n";
    }

    /** 记录 merge 实际下发的命令，断言 -o 存在且无 --force。 */
    private static final class RecordingRunner extends GitCommandRunner {
        private final List<String[]> commands = new ArrayList<>();

        RecordingRunner(AppProperties props) {
            super(props);
        }

        @Override
        public GitResult run(Path workDir, String repoKey, Long taskId, BooleanSupplier cancelCheck,
                             long deadlineMillis, Map<String, String> extraEnv, String... command) {
            commands.add(command.clone());
            return super.run(workDir, repoKey, taskId, cancelCheck, deadlineMillis, extraEnv, command);
        }
    }
}
