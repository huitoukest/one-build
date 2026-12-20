package com.onebuild.git;

import com.onebuild.common.CryptoService;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.project.Project;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GitAuthProviderTest {

    private static final String KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAB3NzaC1\n"
            + "-----END OPENSSH PRIVATE KEY-----";

    @TempDir
    Path temp;

    private AppProperties props;
    private CredentialRepository repository;
    private CryptoService crypto;
    private GitAuthProvider provider;
    private Path home;

    @BeforeEach
    void setUp() {
        home = temp.resolve("home");
        props = new AppProperties();
        props.setHome(home.toString());
        props.getSecurity().setMasterKey("unit-test-master-key");
        crypto = new CryptoService(props);
        repository = mock(CredentialRepository.class);
        provider = new GitAuthProvider(props, repository, crypto);
    }

    @Test
    void filePathDoesNotDecryptCredential() {
        CryptoService spyCrypto = mock(CryptoService.class);
        GitAuthProvider p = new GitAuthProvider(props, repository, spyCrypto);
        Project project = project("FILE_PATH", 1L);

        GitAuthSession session = p.open(project);

        assertTrue(session.env().isEmpty());
        assertTrue(session.secrets().isEmpty());
        assertFalse(session.tempDir() != null && Files.exists(session.tempDir()));
        verifyNoInteractions(spyCrypto);
    }

    @Test
    void httpTokenUsesDefaultUsernameAndInjectsAskpass() throws Exception {
        stub(1L, "TOKEN", null, "tok-Secret-123");
        Path dir;

        try (GitAuthSession session = provider.open("http://127.0.0.1:1/repo.git", "GIT_HTTP", 1L)) {
            dir = session.tempDir();
            assertNotNull(dir);
            assertTrue(dir.getFileName().toString().startsWith("git-auth-"));
            assertEquals("oauth2", Files.readString(dir.resolve("username")));
            assertEquals("tok-Secret-123", Files.readString(dir.resolve("password")));
            assertTrue(session.secrets().contains("tok-Secret-123"));
            Map<String, String> env = session.env();
            assertEquals("force", env.get("GIT_ASKPASS_REQUIRE"));
            assertEquals("1", env.get("GIT_CONFIG_COUNT"));
            assertEquals("credential.helper", env.get("GIT_CONFIG_KEY_0"));
            assertEquals("", env.get("GIT_CONFIG_VALUE_0"));
            assertTrue(env.get("GIT_ASKPASS").contains("askpass"));
            assertTrue(env.get("OB_GIT_ASKPASS_DIR").contains("git-auth-"));
            if (!isWindows()) {
                assertEquals("rwx------",
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("password"))));
                assertEquals("rwx------",
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
            }
        }
        assertFalse(Files.exists(dir));
    }

    @Test
    void httpUsernamePasswordUsesGivenUsernameAndRejectsBlank() throws Exception {
        stub(2L, "USERNAME_PASSWORD", "alice", "pa55word");
        Path dir;
        try (GitAuthSession session = provider.open("https://host/repo.git", "GIT_HTTP", 2L)) {
            dir = session.tempDir();
            assertEquals("alice", Files.readString(dir.resolve("username")));
            assertTrue(session.secrets().contains("pa55word"));
        }
        assertFalse(Files.exists(dir));

        stub(3L, "USERNAME_PASSWORD", null, "pa55word");
        GitAuthException e = assertThrows(GitAuthException.class,
                () -> provider.open("https://host/repo.git", "GIT_HTTP", 3L));
        assertTrue(e.getMessage().contains("用户名"), e.getMessage());
    }

    @Test
    void httpRejectsSshKeyCredential() {
        stub(4L, "SSH_KEY", null, KEY);
        GitAuthException e = assertThrows(GitAuthException.class,
                () -> provider.open("https://host/repo.git", "GIT_HTTP", 4L));
        assertTrue(e.getMessage().contains("TOKEN"), e.getMessage());
    }

    @Test
    void sshInjectsCommandAndKeyAndCleans() throws Exception {
        stub(5L, "SSH_KEY", null, KEY);
        props.getGit().setSshProgram("ssh-test");
        Path dir;

        try (GitAuthSession session = provider.open("git@host:repo.git", "GIT_SSH", 5L)) {
            dir = session.tempDir();
            assertEquals(KEY + "\n", Files.readString(dir.resolve("id_key")));
            String command = session.env().get("GIT_SSH_COMMAND");
            assertNotNull(command);
            assertTrue(command.contains("ssh-test"), command);
            assertTrue(command.contains("-i "), command);
            assertTrue(command.contains("-o IdentitiesOnly=yes"), command);
            assertTrue(command.contains("-o BatchMode=yes"), command);
            assertTrue(command.contains("-o PasswordAuthentication=no"), command);
            assertTrue(command.contains("StrictHostKeyChecking=accept-new"), command);
            assertTrue(command.contains("UserKnownHostsFile="), command);
            assertFalse(command.contains("\\"), command);
            assertTrue(session.secrets().contains(KEY));
            if (!isWindows()) {
                assertEquals("rw-------",
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("id_key"))));
            }
        }
        assertFalse(Files.exists(dir));
    }

    @Test
    void sshNormalizesPrivateKeyBeforeWritingTempFile() throws Exception {
        // 模拟 Windows/文本粘贴常见问题：BOM + CRLF + 缺少末尾换行
        String rawKey = "\uFEFF" + KEY.replace("\n", "\r\n");
        stub(12L, "SSH_KEY", null, rawKey);
        Path dir;
        try (GitAuthSession session = provider.open("git@host:repo.git", "GIT_SSH", 12L)) {
            dir = session.tempDir();
            byte[] bytes = Files.readAllBytes(dir.resolve("id_key"));
            String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(KEY + "\n", content);
            assertFalse(content.contains("\r"), "临时私钥不得含 CR");
            assertFalse(content.startsWith("\uFEFF"), "临时私钥不得含 BOM");
            assertTrue(content.endsWith("\n"), "OpenSSH 要求私钥文件以换行结尾");
        }
        assertFalse(Files.exists(dir));

        // 模拟复制粘贴把 PEM 头/正文/尾折叠为单行空格分隔
        String collapsed = KEY.replace("\n", " ");
        stub(13L, "SSH_KEY", null, collapsed);
        Path collapsedDir;
        try (GitAuthSession session = provider.open("git@host:repo.git", "GIT_SSH", 13L)) {
            collapsedDir = session.tempDir();
            assertEquals(KEY + "\n", Files.readString(collapsedDir.resolve("id_key")));
        }
        assertFalse(Files.exists(collapsedDir));
    }

    @Test
    void sshStrictUsesPersistentHostsAndSkipsCopy() throws Exception {
        stub(6L, "SSH_KEY", null, KEY);
        props.getGit().setSshKnownHosts("strict");
        Path dir;
        try (GitAuthSession session = provider.open("ssh://git@host/repo.git", "GIT_SSH", 6L)) {
            dir = session.tempDir();
            String command = session.env().get("GIT_SSH_COMMAND");
            assertTrue(command.contains("StrictHostKeyChecking=yes"), command);
            assertFalse(Files.exists(dir.resolve("known_hosts")));
        }
        assertFalse(Files.exists(dir));
    }

    @Test
    void sshRequiresSshKeyCredentialAndValidPolicy() {
        stub(7L, "TOKEN", null, "tok");
        GitAuthException missing = assertThrows(GitAuthException.class,
                () -> provider.open("git@host:repo.git", "GIT_SSH", 7L));
        assertTrue(missing.getMessage().contains("SSH_KEY"), missing.getMessage());

        stub(8L, "SSH_KEY", null, KEY);
        props.getGit().setSshKnownHosts("bogus");
        GitAuthException policy = assertThrows(GitAuthException.class,
                () -> provider.open("git@host:repo.git", "GIT_SSH", 8L));
        assertTrue(policy.getMessage().contains("ssh-known-hosts"), policy.getMessage());
    }

    @Test
    void tempDirsAreUniqueAndPrefixed() {
        stub(9L, "TOKEN", null, "tok-unique-value");
        try (GitAuthSession a = provider.open("http://host/a.git", "GIT_HTTP", 9L);
             GitAuthSession b = provider.open("http://host/b.git", "GIT_HTTP", 9L)) {
            assertNotNull(a.tempDir());
            assertNotNull(b.tempDir());
            assertFalse(a.tempDir().equals(b.tempDir()));
            assertEquals(home.resolve("tmp"), a.tempDir().getParent());
            assertTrue(a.tempDir().getFileName().toString().startsWith("git-auth-"));
            assertTrue(b.tempDir().getFileName().toString().startsWith("git-auth-"));
        }
    }

    @Test
    void closeIsIdempotentAndMergesKnownHosts() throws Exception {
        stub(10L, "SSH_KEY", null, KEY);
        GitAuthSession session = provider.open("git@host:repo.git", "GIT_SSH", 10L);
        Path sessionHosts = session.tempDir().resolve("known_hosts");
        Files.writeString(sessionHosts, "host-a ssh-ed25519 AAAA\n");
        session.close();
        session.close();

        Path persistent = home.resolve("known_hosts");
        assertTrue(Files.exists(persistent));
        assertTrue(Files.readString(persistent).contains("host-a ssh-ed25519 AAAA"));
        assertFalse(Files.exists(session.tempDir()));
    }

    @Test
    void decryptFailureThrowsMaskedException() {
        Credential broken = new Credential();
        broken.setId(11L);
        broken.setAuthType("TOKEN");
        broken.setSecretCipher("enc:not-valid-base64!!!");
        when(repository.findById(11L)).thenReturn(Optional.of(broken));

        GitAuthException e = assertThrows(GitAuthException.class,
                () -> provider.open("http://host/r.git", "GIT_HTTP", 11L));
        assertTrue(e.getMessage().contains("解密失败"), e.getMessage());
        assertFalse(e.getMessage().contains("not-valid-base64"), e.getMessage());
    }

    private void stub(Long id, String authType, String username, String plain) {
        Credential credential = new Credential();
        credential.setId(id);
        credential.setName("cred-" + id);
        credential.setAuthType(authType);
        credential.setUsername(username);
        credential.setSecretCipher(crypto.encrypt(plain));
        when(repository.findById(id)).thenReturn(Optional.of(credential));
    }

    private static Project project(String repoType, Long credentialId) {
        Project project = new Project();
        project.setId(1L);
        project.setRepoUrl("/tmp/repo");
        project.setRepoType(repoType);
        project.setCredentialId(credentialId);
        return project;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
