package com.onebuild.svn;

import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.GitAuthException;
import com.onebuild.project.RepoType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SvnAuthSecurityTest {

    private static final String TEST_KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\n"
            + "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW\n"
            + "QyNTUxOQAAACDfakekeyfakekeyfakekeyfakekeyfakekeyfakekeyfakekeyAAA\n"
            + "-----END OPENSSH PRIVATE KEY-----\n";

    @TempDir
    Path temp;

    private AppProperties props;
    private CredentialRepository credentialRepository;
    private CryptoService crypto;
    private SvnAuthProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        props = new AppProperties();
        props.setHome(temp.resolve("home").toString());
        props.getSecurity().setMasterKey("auth-test-master-key");
        props.getGit().setKnownHostsFile(temp.resolve("known_hosts").toString());
        crypto = new CryptoService(props);
        credentialRepository = mock(CredentialRepository.class);
        provider = new SvnAuthProvider(props, credentialRepository, crypto);
        Files.createDirectories(temp.resolve("home").resolve("tmp"));
    }

    private Credential credential(long id, String type, String username, String secret) {
        Credential c = new Credential();
        c.setId(id);
        c.setName("cred-" + id);
        c.setAuthType(type);
        c.setUsername(username);
        c.setSecretCipher(crypto.encrypt(secret));
        when(credentialRepository.findById(id)).thenReturn(Optional.of(c));
        return c;
    }

    @Test
    void passwordGoesThroughStdinNeverCommandLineAndTempIsCleaned() {
        String password = "super-secret-svn-pass-123";
        credential(1L, "USERNAME_PASSWORD", "alice", password);
        Path[] tempDir = new Path[1];
        String[] stdin = new String[1];
        try (SvnAuthSession session = provider.open("svn://svn.example.test/repo", 1L)) {
            tempDir[0] = session.tempDir();
            stdin[0] = session.stdinSecret();
            assertNotNull(tempDir[0]);
            assertTrue(Files.isDirectory(tempDir[0]));
            List<String> args = session.globalArgs();
            assertTrue(args.contains("--non-interactive"));
            assertTrue(args.contains("--no-auth-cache"));
            assertTrue(args.contains("--config-dir"));
            assertTrue(args.contains("--password-from-stdin"));
            assertTrue(args.contains("--username"));
            for (String arg : args) {
                assertFalse(arg.contains(password), "密码不得出现在命令行参数: " + arg);
            }
            assertEquals(password, session.stdinSecret());
            assertTrue(session.secrets().contains(password));
            // 仅临时 config-dir，不写默认缓存
            Path configDir = Path.of(args.get(args.indexOf("--config-dir") + 1));
            assertTrue(configDir.startsWith(tempDir[0]));
            assertFalse(session.env().containsKey("SVN_SSH"));
        }
        assertFalse(Files.exists(tempDir[0]), "认证临时目录应在 close 后清理");
    }

    @Test
    void sshSessionUsesSvnSshWithTempKeyAndKnownHosts() {
        String secretKey = TEST_KEY;
        credential(2L, "SSH_KEY", null, secretKey);
        Path[] tempDir = new Path[1];
        try (SvnAuthSession session = provider.open("svn+ssh://user@svn.example.test/repo", 2L)) {
            tempDir[0] = session.tempDir();
            String svnSsh = session.env().get("SVN_SSH");
            assertNotNull(svnSsh);
            assertTrue(svnSsh.contains("-i "), svnSsh);
            assertTrue(svnSsh.contains("StrictHostKeyChecking=accept-new"), svnSsh);
            assertTrue(svnSsh.contains("BatchMode=yes"), svnSsh);
            assertTrue(svnSsh.contains("IdentitiesOnly=yes"), svnSsh);
            assertTrue(session.globalArgs().contains("--no-auth-cache"));
            assertFalse(session.globalArgs().contains("--password-from-stdin"));
            assertTrue(Files.exists(tempDir[0].resolve("id_key")));
            for (String arg : session.globalArgs()) {
                assertFalse(arg.contains("BEGIN OPENSSH"), "私钥不得进入参数");
            }
        }
        assertFalse(Files.exists(tempDir[0]), "SSH 临时目录应在 close 后清理");
    }

    @Test
    void anonymousAndCredentialTypeMismatch() {
        Path[] dir = new Path[1];
        try (SvnAuthSession session = provider.open("https://svn.example.test/repo", null)) {
            dir[0] = session.tempDir();
            assertTrue(session.globalArgs().contains("--no-auth-cache"));
            assertFalse(session.globalArgs().contains("--password-from-stdin"));
            assertEquals(null, session.stdinSecret());
        }
        assertFalse(Files.exists(dir[0]));
        credential(3L, "TOKEN", "oauth2", "token-value");
        assertThrows(GitAuthException.class, () -> provider.open("https://svn.example.test/repo", 3L));
        credential(4L, "USERNAME_PASSWORD", "alice", "pwd");
        assertThrows(GitAuthException.class, () -> provider.open("svn+ssh://user@host/repo", 4L));
        assertThrows(GitAuthException.class, () -> provider.open("svn+ssh://user@host/repo", null));
    }

    @Test
    void validateRulesRejectsUnsafeOrIncompatibleInputs() {
        CredentialRepository creds = mock(CredentialRepository.class);
        props.getSecurity().setMasterKey("auth-test-master-key");
        SvnService svn = new SvnService(props, new SvnCommandRunner(props), provider, creds,
                new com.onebuild.git.GitService(props, new com.onebuild.git.GitCommandRunner(props)));
        when(creds.findById(10L)).thenReturn(Optional.of(credentialEntity(10L, "TOKEN", "oauth2")));
        when(creds.findById(11L)).thenReturn(Optional.of(credentialEntity(11L, "USERNAME_PASSWORD", " ")));
        when(creds.findById(12L)).thenReturn(Optional.of(credentialEntity(12L, "USERNAME_PASSWORD", "alice")));
        when(creds.findById(13L)).thenReturn(Optional.of(credentialEntity(13L, "SSH_KEY", null)));
        when(creds.findById(14L)).thenReturn(Optional.of(credentialEntity(14L, "USERNAME_PASSWORD", "alice")));

        // 合法组合
        svn.validateRules("svn://host/repo", 12L);
        svn.validateRules("https://host/repo", 12L);
        svn.validateRules("svn://host/repo", null);
        svn.validateRules("svn+ssh://user@host/repo", 13L);
        svn.validateRules("file:///tmp/repo", null);

        // 非法组合
        assertThrows(ApiException.class, () -> svn.validateRules("ftp://host/repo", null));
        assertThrows(ApiException.class, () -> svn.validateRules("svn://user:pass@host/repo", null));
        assertThrows(ApiException.class, () -> svn.validateRules("file:///tmp/repo", 12L));
        assertThrows(ApiException.class, () -> svn.validateRules("svn://host/repo", 10L));
        assertThrows(ApiException.class, () -> svn.validateRules("svn://host/repo", 11L));
        assertThrows(ApiException.class, () -> svn.validateRules("svn+ssh://user@host/repo", 14L));
        assertThrows(ApiException.class, () -> svn.validateRules("svn+ssh://user@host/repo", null));
        assertThrows(ApiException.class, () -> svn.validateRules("svn://host/repo", 13L));
    }

    private Credential credentialEntity(long id, String type, String username) {
        Credential c = new Credential();
        c.setId(id);
        c.setName("c" + id);
        c.setAuthType(type);
        c.setUsername(username);
        c.setSecretCipher(crypto.encrypt("secret"));
        return c;
    }

    @Test
    void missingCliReturnsClearErrorAndErrorMapperScrubsSecrets() {
        props.getSvn().setCli("definitely-missing-svn-cli-" + System.nanoTime());
        SvnService svn = new SvnService(props, new SvnCommandRunner(props), provider,
                mock(CredentialRepository.class),
                new com.onebuild.git.GitService(props, new com.onebuild.git.GitCommandRunner(props)));
        assertFalse(svn.isCliAvailable());
        ApiException e = assertThrows(ApiException.class, svn::requireCli);
        assertTrue(e.getMessage().contains("svn") && e.getMessage().contains("Subversion"));
        svn.resetCliCache();

        String secret = "very-secret-password-xyz";
        String scrubbed = SvnErrorMapper.describe(
                "svn: E170001: Authentication failed for user alice password=" + secret,
                1, List.of(secret), "SVN 连接失败");
        assertFalse(scrubbed.contains(secret));
        assertTrue(scrubbed.contains("认证失败"), scrubbed);
        String conflictErr = SvnErrorMapper.describe("svn: E155015: text conflict", 1, List.of(), "合并");
        assertTrue(conflictErr.contains("冲突"), conflictErr);
    }
}
