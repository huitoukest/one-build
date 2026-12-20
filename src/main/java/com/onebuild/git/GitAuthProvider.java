package com.onebuild.git;

import com.onebuild.common.CryptoService;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 远程 Git 认证注入：按仓库类型创建一次性临时认证材料并注入 git 进程环境。
 *
 * <p>不依赖 {@code CredentialService}（避免与其 → GitService 形成循环）；FILE_PATH 直接 noop
 * 且不解密凭证。每次 open 独立目录，close 幂等清理；known_hosts 会话副本在会话结束时合并回写。
 */
@Component
public class GitAuthProvider {

    private static final Logger log = LoggerFactory.getLogger(GitAuthProvider.class);
    private static final ReentrantLock KNOWN_HOSTS_LOCK = new ReentrantLock();
    private static final String ACCEPT_NEW = "accept-new";
    private static final String STRICT = "strict";

    private final AppProperties props;
    private final CredentialRepository credentialRepository;
    private final CryptoService cryptoService;

    @Autowired
    public GitAuthProvider(AppProperties props, CredentialRepository credentialRepository,
                           CryptoService cryptoService) {
        this.props = props;
        this.credentialRepository = credentialRepository;
        this.cryptoService = cryptoService;
    }

    public GitAuthSession open(Project project) {
        return open(project.getRepoUrl(), project.getRepoType(), project.getCredentialId());
    }

    /**
     * 按类型打开认证会话。
     *
     * @param repoUrl 仓库地址（仅用于日志上下文，不写入秘密）
     * @param repoType FILE_PATH / GIT_HTTP / GIT_SSH
     * @param credentialId 凭证 ID，可为空
     * @return 认证会话，调用方必须 try-with-resources
     */
    public GitAuthSession open(String repoUrl, String repoType, Long credentialId) {
        RepoType type;
        try {
            type = RepoType.of(repoType);
        } catch (IllegalArgumentException e) {
            throw new GitAuthException(Masking.mask(e.getMessage()));
        }
        if (type == RepoType.FILE_PATH) {
            return GitAuthSession.noop();
        }
        if (type == RepoType.GIT_HTTP) {
            if (credentialId == null) {
                return GitAuthSession.noop();
            }
            return openHttp(credentialId);
        }
        return openSsh(credentialId);
    }

    private GitAuthSession openHttp(Long credentialId) {
        Credential credential = load(credentialId);
        String authType = credential.getAuthType();
        if (!"TOKEN".equals(authType) && !"USERNAME_PASSWORD".equals(authType)) {
            throw new GitAuthException("GIT_HTTP 仅支持 TOKEN 或 USERNAME_PASSWORD 凭证");
        }
        String password = decrypt(credential);
        String username;
        if ("USERNAME_PASSWORD".equals(authType)) {
            username = credential.getUsername();
            if (username == null || username.isBlank()) {
                throw new GitAuthException("USERNAME_PASSWORD 凭证的用户名不能为空");
            }
        } else {
            username = credential.getUsername() == null || credential.getUsername().isBlank()
                    ? "oauth2" : credential.getUsername();
        }

        Path temp = createTempDir();
        try {
            Path usernameFile = temp.resolve("username");
            Path passwordFile = temp.resolve("password");
            writeSecret(usernameFile, username);
            writeSecret(passwordFile, password);

            boolean windows = isWindows();
            String askpassName = windows ? "askpass.cmd" : "askpass.sh";
            Path askpass = temp.resolve(askpassName);
            writeSecret(askpass, windows ? windowsAskpassScript() : posixAskpassScript());
            if (!windows) {
                setPosix(askpass, "rwx------");
            }

            Map<String, String> env = new java.util.LinkedHashMap<>();
            env.put("GIT_ASKPASS", toPathString(askpass));
            env.put("OB_GIT_ASKPASS_DIR", toPathString(temp));
            env.put("GIT_ASKPASS_REQUIRE", "force");
            env.put("GIT_CONFIG_COUNT", "1");
            env.put("GIT_CONFIG_KEY_0", "credential.helper");
            env.put("GIT_CONFIG_VALUE_0", "");
            env.put("GIT_TERMINAL_PROMPT", "0");

            List<String> secrets = new ArrayList<>();
            if (username.length() >= 4) {
                secrets.add(username);
            }
            secrets.add(password);
            return GitAuthSession.of(env, secrets, temp, () -> deleteRecursively(temp));
        } catch (Exception e) {
            deleteRecursively(temp);
            if (e instanceof GitAuthException) {
                throw (GitAuthException) e;
            }
            throw new GitAuthException("构造 HTTP 认证材料失败", e);
        }
    }

    private GitAuthSession openSsh(Long credentialId) {
        if (credentialId == null) {
            throw new GitAuthException("GIT_SSH 需要绑定 SSH_KEY 凭证");
        }
        Credential credential = load(credentialId);
        if (!"SSH_KEY".equals(credential.getAuthType())) {
            throw new GitAuthException("GIT_SSH 需要绑定 SSH_KEY 凭证");
        }
        String policy = props.getGit().getSshKnownHosts();
        boolean acceptNew = ACCEPT_NEW.equalsIgnoreCase(policy);
        boolean strict = STRICT.equalsIgnoreCase(policy);
        if (!acceptNew && !strict) {
            throw new GitAuthException("one-build.git.ssh-known-hosts 仅支持 accept-new / strict");
        }
        String privateKey = decrypt(credential);
        String sshProgram = props.getGit().getSshProgram();
        if (sshProgram == null || sshProgram.isBlank()) {
            sshProgram = "ssh";
        }

        Path persistent = knownHostsFile();
        Path temp = createTempDir();
        try {
            Path keyFile = temp.resolve("id_key");
            writePrivateKey(keyFile, privateKey);

            String keyPath = toSshPath(keyFile);
            String hostsPath = toSshPath(acceptNew ? ensureCopy(persistent, temp.resolve("known_hosts")) : persistent);
            String checking = acceptNew ? "accept-new" : "yes";
            String command = sshProgram
                    + " -i \"" + keyPath + "\""
                    + " -o IdentitiesOnly=yes"
                    + " -o BatchMode=yes"
                    + " -o PasswordAuthentication=no"
                    + " -o StrictHostKeyChecking=" + checking
                    + " -o UserKnownHostsFile=\"" + hostsPath + "\""
                    + " -o ConnectTimeout=15";

            Map<String, String> env = new java.util.LinkedHashMap<>();
            env.put("GIT_SSH_COMMAND", command);
            env.put("GIT_TERMINAL_PROMPT", "0");

            Path sessionHosts = acceptNew ? temp.resolve("known_hosts") : null;
            return GitAuthSession.of(env, List.of(privateKey), temp,
                    () -> {
                        if (acceptNew && sessionHosts != null) {
                            mergeKnownHosts(sessionHosts, persistent);
                        }
                        deleteRecursively(temp);
                    });
        } catch (Exception e) {
            deleteRecursively(temp);
            if (e instanceof GitAuthException) {
                throw (GitAuthException) e;
            }
            throw new GitAuthException("构造 SSH 认证材料失败", e);
        }
    }

    private Credential load(Long credentialId) {
        return credentialRepository.findById(credentialId)
                .orElseThrow(() -> new GitAuthException("凭证不可用：凭证不存在"));
    }

    private String decrypt(Credential credential) {
        try {
            return cryptoService.decrypt(credential.getSecretCipher());
        } catch (Exception e) {
            throw new GitAuthException("凭证不可用：解密失败", e);
        }
    }

    private Path home() {
        return Paths.get(props.getHome()).toAbsolutePath().normalize();
    }

    private Path createTempDir() {
        try {
            Path root = home().resolve("tmp");
            Files.createDirectories(root);
            Path temp = Files.createTempDirectory(root, "git-auth-");
            if (!isWindows()) {
                setPosix(temp, "rwx------");
            } else {
                restrictToOwner(temp);
            }
            return temp;
        } catch (IOException e) {
            throw new GitAuthException("创建认证临时目录失败", e);
        }
    }

    private Path knownHostsFile() {
        String configured = props.getGit().getKnownHostsFile();
        Path path = configured == null || configured.isBlank()
                ? home().resolve("known_hosts")
                : Paths.get(configured);
        path = path.toAbsolutePath().normalize();
        try {
            Files.createDirectories(path.getParent());
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(path);
                if (!isWindows()) {
                    setPosix(path, "rw-------");
                } else {
                    restrictToOwner(path);
                }
            }
        } catch (IOException e) {
            throw new GitAuthException("创建 known_hosts 文件失败", e);
        }
        return path;
    }

    private Path ensureCopy(Path source, Path target) throws IOException {
        Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (!isWindows()) {
            setPosix(target, "rw-------");
        }
        return target;
    }

    private void writeSecret(Path path, String value) throws IOException {
        Files.write(path, value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8));
        if (!isWindows()) {
            setPosix(path, "rw-------");
        } else {
            restrictToOwner(path);
        }
    }

    /** SSH 私钥写入前规范化：OpenSSH 要求无 BOM、LF、末尾换行，缺失会报 invalid format。 */
    private void writePrivateKey(Path path, String value) throws IOException {
        writeSecret(path, com.onebuild.common.SshKeyNormalizer.normalize(value));
    }

    private void setPosix(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("POSIX 权限设置不可用: {}", path);
        }
    }

    /** Windows 尽力把文件/目录 ACL 收敛到当前用户；失败只 debug，不阻断。 */
    private void restrictToOwner(Path path) {
        try {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (view == null) {
                return;
            }
            UserPrincipal owner = view.getOwner();
            AclEntry entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(EnumSet.of(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT))
                    .build();
            view.setAcl(List.of(entry));
        } catch (Exception e) {
            log.debug("ACL 收敛失败（忽略）: {}", path);
        }
    }

    private static String posixAskpassScript() {
        return "#!/bin/sh\n"
                + "case \"$1\" in\n"
                + "  *sername*) printf '%s' \"$(cat \"$OB_GIT_ASKPASS_DIR/username\")\" ;;\n"
                + "  *)         printf '%s' \"$(cat \"$OB_GIT_ASKPASS_DIR/password\")\" ;;\n"
                + "esac\n";
    }

    private static String windowsAskpassScript() {
        return "@echo off\r\n"
                + "echo %* | findstr /i \"sername\" >nul\r\n"
                + "if %errorlevel%==0 (type \"%OB_GIT_ASKPASS_DIR%\\username\") "
                + "else (type \"%OB_GIT_ASKPASS_DIR%\\password\")\r\n";
    }

    private String toPathString(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /** 统一正斜杠并拒绝路径中的双引号，避免注入 GIT_SSH_COMMAND。 */
    private String toSshPath(Path path) {
        String value = toPathString(path);
        if (value.contains("\"")) {
            throw new GitAuthException("SSH 路径包含非法引号");
        }
        return value;
    }

    private void mergeKnownHosts(Path session, Path persistent) {
        try {
            if (!Files.exists(session, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            KNOWN_HOSTS_LOCK.lock();
            try {
                Files.createDirectories(persistent.getParent());
                Set<String> existing = new LinkedHashSet<>();
                if (Files.exists(persistent, LinkOption.NOFOLLOW_LINKS)) {
                    existing.addAll(Files.readAllLines(persistent, StandardCharsets.UTF_8));
                }
                List<String> additions = new ArrayList<>();
                for (String line : Files.readAllLines(session, StandardCharsets.UTF_8)) {
                    String trimmed = line.strip();
                    if (!trimmed.isBlank() && existing.add(trimmed)) {
                        additions.add(trimmed);
                    }
                }
                if (!additions.isEmpty()) {
                    Files.write(persistent, additions, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
            } finally {
                KNOWN_HOSTS_LOCK.unlock();
            }
        } catch (Exception e) {
            log.debug("合并 known_hosts 失败（忽略）: {}", persistent, e);
        }
    }

    private void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> failed = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                deleteOne(path, failed);
            }
        } catch (Exception e) {
            log.debug("清理认证临时目录失败: {}", root, e);
            return;
        }
        for (Path path : failed) {
            deleteOne(path, new ArrayList<>());
        }
    }

    private void deleteOne(Path path, List<Path> failed) {
        try {
            path.toFile().setWritable(true);
            Files.deleteIfExists(path);
        } catch (Exception e) {
            failed.add(path);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
