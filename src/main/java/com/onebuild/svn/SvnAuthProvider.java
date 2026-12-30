package com.onebuild.svn;

import com.onebuild.common.CryptoService;
import com.onebuild.common.Masking;
import com.onebuild.common.SshKeyNormalizer;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.GitAuthException;
import com.onebuild.project.Project;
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
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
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
 * SVN 认证/隔离材料：临时 config-dir、--no-auth-cache、--password-from-stdin、
 * SSH 临时私钥/known_hosts 会话副本；不落默认 auth 缓存，不留明文密码在命令行。
 */
@Component
public class SvnAuthProvider {

    private static final Logger log = LoggerFactory.getLogger(SvnAuthProvider.class);
    private static final ReentrantLock KNOWN_HOSTS_LOCK = new ReentrantLock();
    private static final String ACCEPT_NEW = "accept-new";
    private static final String STRICT = "strict";

    private final AppProperties props;
    private final CredentialRepository credentialRepository;
    private final CryptoService cryptoService;

    @Autowired
    public SvnAuthProvider(AppProperties props, CredentialRepository credentialRepository,
                           CryptoService cryptoService) {
        this.props = props;
        this.credentialRepository = credentialRepository;
        this.cryptoService = cryptoService;
    }

    public SvnAuthSession open(Project project) {
        return open(project.getRepoUrl(), project.getCredentialId());
    }

    public SvnAuthSession open(String repoUrl, Long credentialId) {
        String scheme = SvnPaths.schemeOf(repoUrl);
        if ("file".equals(scheme)) {
            return anonymous();
        }
        if ("svn+ssh".equals(scheme) && credentialId == null) {
            throw new GitAuthException("svn+ssh 需要绑定 SSH_KEY 凭证");
        }
        if (credentialId == null) {
            return anonymous();
        }
        Credential credential = credentialRepository.findById(credentialId)
                .orElseThrow(() -> new GitAuthException("凭证不可用：凭证不存在"));
        if ("svn+ssh".equals(scheme)) {
            return openSsh(credential);
        }
        if ("svn".equals(scheme) || "http".equals(scheme) || "https".equals(scheme)) {
            return openPassword(credential);
        }
        throw new GitAuthException("不支持的 SVN 地址协议: " + scheme);
    }

    private SvnAuthSession anonymous() {
        Path temp = createTempDir("svn-anon-");
        try {
            Path configDir = configDir(temp);
            List<String> args = List.of("--non-interactive", "--no-auth-cache",
                    "--config-dir", configDir.toString());
            return SvnAuthSession.of(Map.of(), args, List.of(), null, temp,
                    () -> deleteRecursively(temp));
        } catch (Exception e) {
            deleteRecursively(temp);
            throw new GitAuthException("创建 SVN 临时配置目录失败", e);
        }
    }

    private SvnAuthSession openPassword(Credential credential) {
        if (!"USERNAME_PASSWORD".equals(credential.getAuthType())) {
            throw new GitAuthException("SVN 仅支持 USERNAME_PASSWORD 或 SSH_KEY 凭证（TOKEN 不适用）");
        }
        String username = credential.getUsername();
        if (username == null || username.isBlank()) {
            throw new GitAuthException("USERNAME_PASSWORD 凭证的用户名不能为空");
        }
        String password = decrypt(credential);
        Path temp = createTempDir("svn-auth-");
        try {
            Path configDir = configDir(temp);
            List<String> args = new ArrayList<>();
            args.add("--non-interactive");
            args.add("--no-auth-cache");
            args.add("--config-dir");
            args.add(configDir.toString());
            args.add("--username");
            args.add(username);
            args.add("--password-from-stdin");
            List<String> secrets = new ArrayList<>();
            secrets.add(password);
            if (username.length() >= 4) {
                secrets.add(username);
            }
            return SvnAuthSession.of(Map.of(), args, secrets, password, temp,
                    () -> deleteRecursively(temp));
        } catch (Exception e) {
            deleteRecursively(temp);
            if (e instanceof GitAuthException) {
                throw (GitAuthException) e;
            }
            throw new GitAuthException("构造 SVN 密码认证材料失败", e);
        }
    }

    private SvnAuthSession openSsh(Credential credential) {
        if (!"SSH_KEY".equals(credential.getAuthType())) {
            throw new GitAuthException("svn+ssh 需要绑定 SSH_KEY 凭证");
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
        Path temp = createTempDir("svn-ssh-");
        try {
            Path configDir = configDir(temp);
            Path keyFile = temp.resolve("id_key");
            writeSecret(keyFile, SshKeyNormalizer.normalize(privateKey));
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
            env.put("SVN_SSH", command);
            List<String> args = List.of("--non-interactive", "--no-auth-cache",
                    "--config-dir", configDir.toString());
            Path sessionHosts = acceptNew ? temp.resolve("known_hosts") : null;
            return SvnAuthSession.of(env, args, List.of(privateKey), null, temp,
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
            throw new GitAuthException("构造 SVN SSH 认证材料失败", e);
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

    private Path configDir(Path temp) throws IOException {
        Path configDir = temp.resolve("config");
        Files.createDirectories(configDir);
        if (!isWindows()) {
            setPosix(configDir, "rwx------");
        } else {
            restrictToOwner(configDir);
        }
        return configDir;
    }

    private Path home() {
        return Paths.get(props.getHome()).toAbsolutePath().normalize();
    }

    private Path createTempDir(String prefix) {
        try {
            Path root = home().resolve("tmp");
            Files.createDirectories(root);
            Path temp = Files.createTempDirectory(root, prefix);
            if (!isWindows()) {
                setPosix(temp, "rwx------");
            } else {
                restrictToOwner(temp);
            }
            return temp;
        } catch (IOException e) {
            throw new GitAuthException("创建 SVN 认证临时目录失败", e);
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

    private void setPosix(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("POSIX 权限设置不可用: {}", path);
        }
    }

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

    private String toPathString(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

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
            log.debug("清理 SVN 认证临时目录失败: {}", root, e);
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

    /** 仅用于测试/错误信息：脱敏后的地址。 */
    static String safeUrl(String url) {
        return Masking.mask(url);
    }
}
