package com.onebuild.git;

import com.onebuild.common.CryptoService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.support.FakeSsh;
import com.onebuild.project.Project;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 受支持平台上以 fake-ssh 真实走 GIT_SSH 校验/拉取/推送链路（不伪造通过）。 */
class SshAuthInjectionTest {

    private static final String KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAB3NzaC1\n"
            + "-----END OPENSSH PRIVATE KEY-----";

    @TempDir
    Path temp;

    private AppProperties props;
    private GitCommandRunner runner;
    private GitService gitService;
    private MergeService mergeService;
    private WorkspaceService workspaceService;
    private Path marker;
    private Project project;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        Path home = temp.resolve("home");
        marker = temp.resolve("fake-ssh.marker");
        Files.deleteIfExists(marker);

        props = new AppProperties();
        props.setHome(home.toString());
        props.getWorkspace().setRoot(temp.resolve("workspace-root").toString());
        props.getSecurity().setMasterKey("unit-test-master-key");
        props.getGit().setSshProgram(fakeSshProgram());

        CryptoService crypto = new CryptoService(props);
        CredentialRepository credentials = mock(CredentialRepository.class);
        Credential credential = new Credential();
        credential.setId(1L);
        credential.setAuthType("SSH_KEY");
        credential.setSecretCipher(crypto.encrypt(KEY));
        when(credentials.findById(1L)).thenReturn(Optional.of(credential));

        GitAuthProvider provider = new GitAuthProvider(props, credentials, crypto);
        runner = new GitCommandRunner(props);
        gitService = new GitService(props, runner, provider);
        mergeService = new MergeService(props, runner, gitService, provider);
        workspaceService = new WorkspaceService(gitService, runner, provider);

        createSourceBare();
        String path = repo.toAbsolutePath().toString().replace('\\', '/');
        String url = isWindows() ? "ssh://git@127.0.0.1/" + path : "git@127.0.0.1:" + path;
        project = new Project();
        project.setId(1L);
        project.setName("ssh-project");
        project.setRepoUrl(url);
        project.setRepoType("GIT_SSH");
        project.setCredentialId(1L);
        project.setBaseBranch("master");
    }

    @Test
    void lsRemoteInjectsExpectedSshOptions() throws Exception {
        String output = gitService.lsRemote(project.getRepoUrl(), "GIT_SSH", 1L);
        assertTrue(output.contains("refs/heads/master"), output);

        String trace = markerText();
        assertTrue(trace.contains("VALID"), trace);
        assertTrue(trace.contains("-i"), trace);
        assertTrue(trace.contains("IdentitiesOnly=yes"), trace);
        assertTrue(trace.contains("BatchMode=yes"), trace);
        assertTrue(trace.contains("PasswordAuthentication=no"), trace);
        assertTrue(trace.contains("StrictHostKeyChecking=accept-new"), trace);
        assertTrue(trace.contains("UserKnownHostsFile="), trace);
    }

    @Test
    void mergePushesThroughFakeSsh() throws Exception {
        String target = "auto_merge/ssh_a1";
        MergeOutcome outcome = mergeService.mergeLocal(301L, project, List.of("a1"), target);
        assertEquals(MergeOutcome.Outcome.SUCCESS, outcome.outcome(), outcome.log());
        GitResult pushed = mergeService.pushRemote(301L, project, target, null, 0L);
        assertTrue(pushed.ok(), pushed.output());

        GitResult check = runner.run(repo, "verify:" + repo,
                "git", "rev-parse", "--verify", "refs/heads/" + target);
        assertTrue(check.ok(), check.output());
        assertTrue(markerText().contains("VALID"), markerText());
    }

    @Test
    void workspacePrepareThroughFakeSsh() throws Exception {
        Path workspace = workspaceService.prepare(project, "master");
        assertTrue(Files.exists(workspace.resolve(".git")));
        assertTrue(markerText().contains("VALID"), markerText());
    }

    private String markerText() throws Exception {
        return Files.exists(marker) ? Files.readString(marker) : "";
    }

    private void createSourceBare() throws Exception {
        Path work = temp.resolve("work");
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
        repo = temp.resolve("source.git");
        git(null, "clone", "--bare", work.toString(), repo.toString());
    }

    private void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        GitResult result = runner.run(dir, "fixture:" + dir, command);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " -> " + result.output());
        }
    }

    /** 包装脚本承载长 classpath：Windows cmd 命令行有长度上限，直接写进 GIT_SSH_COMMAND 会失败。 */
    private String fakeSshProgram() throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(entry -> Paths.get(entry).toAbsolutePath().normalize().toString().replace('\\', '/'))
                .collect(Collectors.joining(File.pathSeparator));
        String javaCommand = "java -Dob.fake.ssh.marker=\"" + marker.toString().replace('\\', '/')
                + "\" -cp \"" + classpath + "\" " + FakeSsh.class.getName();
        Path wrapper = temp.resolve(isWindows() ? "fake-ssh.cmd" : "fake-ssh.sh");
        if (isWindows()) {
            Files.writeString(wrapper, "@echo off\r\n" + javaCommand + " %*\r\n");
        } else {
            Files.writeString(wrapper, "#!/bin/sh\nexec " + javaCommand + " \"$@\"\n");
            Files.setPosixFilePermissions(wrapper,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        return wrapper.toAbsolutePath().toString().replace('\\', '/');
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
