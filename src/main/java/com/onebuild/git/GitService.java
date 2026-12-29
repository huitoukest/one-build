package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

@Service
public class GitService {

    private static final Logger log = LoggerFactory.getLogger(GitService.class);
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AppProperties props;
    private final GitCommandRunner runner;
    private final GitAuthProvider authProvider;

    /** 兼容旧测试构造：无认证提供者（远程调用使用 noop 会话）。 */
    public GitService(AppProperties props, GitCommandRunner runner) {
        this(props, runner, null);
    }

    @Autowired
    public GitService(AppProperties props, GitCommandRunner runner, GitAuthProvider authProvider) {
        this.props = props;
        this.runner = runner;
        this.authProvider = authProvider;
    }

    public Path home() {
        return Paths.get(props.getHome()).toAbsolutePath().normalize();
    }

    public Path barePath(Long projectId) {
        return home().resolve(props.getGit().getRepoCacheDir()).resolve(projectId + ".git");
    }

    /**
     * 远程持久工作空间根（仅解析路径字符串，不创建目录）：默认 /home/one-build；空白→默认。
     * Windows 下默认根与根相对路径（/ 或 \ 开头）按应用/jar 所在盘解析（如 D 盘 → D:\home\one-build），
     * 不依赖进程 cwd 所在盘；显式绝对/相对配置语义不变；非 Windows 保持原行为。
     */
    public Path workspaceRoot() {
        return resolveWorkspaceRoot(props.getWorkspace().getRoot(), props.getHome(),
                appDriveRoot(props.getHome()), isWindows());
    }

    /** 是否 Windows；可按 osName 注入便于测试。 */
    static boolean isWindows() {
        return isWindows(System.getProperty("os.name"));
    }

    static boolean isWindows(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 纯函数：按 raw/home/appDrive/windows 解析工作空间根，便于单测覆盖各分支。
     * appDrive 形如 "D:\"（Windows 盘符根），null/空时回退到 cwd 盘。
     */
    static Path resolveWorkspaceRoot(String raw, String home, String appDrive, boolean windows) {
        String value = (raw == null || raw.trim().isEmpty())
                ? AppProperties.Workspace.DEFAULT_ROOT : raw.trim();
        boolean rootRelative = value.startsWith("/") || value.startsWith("\\");
        Path path = Paths.get(value);
        if (windows && rootRelative && !hasDrive(value) && !isUnc(value)) {
            // Windows 根相对（含默认 /home/one-build 与自定义 /data/ws）按应用盘解析
            String drive = (appDrive == null || appDrive.isEmpty()) ? cwdDriveRoot() : appDrive;
            if (drive != null) {
                return Paths.get(drive).resolve(value.substring(1)).toAbsolutePath().normalize();
            }
        }
        if (path.isAbsolute() || rootRelative) {
            return path.toAbsolutePath().normalize();
        }
        return Paths.get(home == null ? "" : home).toAbsolutePath().normalize()
                .resolve(path).toAbsolutePath().normalize();
    }

    /** 推断应用/jar 所在盘符根（如 "D:\"）；依次 code source → classpath 首项 → home → cwd；失败返回 null。 */
    static String appDriveRoot(String homeFallback) {
        if (!isWindows()) {
            return null;
        }
        String root = driveRoot(pathFromCodeSource());
        if (root != null) {
            return root;
        }
        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isBlank()) {
            String first = cp.split(java.util.regex.Pattern.quote(File.pathSeparator), -1)[0];
            root = driveRoot(pathOf(first));
            if (root != null) {
                return root;
            }
        }
        if (homeFallback != null && !homeFallback.isBlank()) {
            root = driveRoot(pathOf(homeFallback));
            if (root != null) {
                return root;
            }
        }
        return cwdDriveRoot();
    }

    /** 兜底：当前工作目录所在盘。 */
    private static String cwdDriveRoot() {
        return driveRoot(pathOf(""));
    }

    /** 从任意路径取 Windows 盘符根（"D:\"）；非盘符根/失败返回 null。 */
    static String driveRoot(Path path) {
        if (path == null || !isWindows()) {
            return null;
        }
        try {
            Path root = path.toAbsolutePath().getRoot();
            if (root == null) {
                return null;
            }
            String s = root.toString();
            return hasDrive(s) ? (s.endsWith("\\") ? s : s + "\\") : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 本类 code source 路径（处理 jar:/嵌套 jar URI），失败返回 null。 */
    static Path pathFromCodeSource() {
        try {
            CodeSource cs = GitService.class.getProtectionDomain().getCodeSource();
            return cs == null || cs.getLocation() == null ? null : pathFromUri(cs.getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    /** URI → 本地 Path；jar: URI 取内层 file 部分。 */
    static Path pathFromUri(URI uri) {
        if (uri == null) {
            return null;
        }
        try {
            if ("jar".equalsIgnoreCase(uri.getScheme())) {
                String ssp = uri.getSchemeSpecificPart();
                int bang = ssp.indexOf("!/");
                if (bang >= 0) {
                    ssp = ssp.substring(0, bang);
                }
                return Paths.get(new URI(ssp));
            }
            return Paths.get(uri);
        } catch (Exception e) {
            return null;
        }
    }

    private static Path pathOf(String value) {
        try {
            return Paths.get(value == null ? "" : value);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasDrive(String s) {
        return s != null && s.length() >= 2 && Character.isLetter(s.charAt(0)) && s.charAt(1) == ':';
    }

    private static boolean isUnc(String s) {
        return s.startsWith("\\\\") || s.startsWith("//");
    }

    /** 目录名固定 {projectId}_{cleanName20}。 */
    public String workspaceDirName(Project project) {
        return project.getId() + "_" + sanitizeWorkspaceName(project.getName());
    }

    /**
     * NFC, keep Unicode L/N/M categories only, first 20 code points, fallback project.
     */
    public static String sanitizeWorkspaceName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "project";
        }
        String nfc = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = 0; i < nfc.length() && count < 20; ) {
            int cp = nfc.codePointAt(i);
            i += Character.charCount(cp);
            boolean keep = switch (Character.getType(cp)) {
                case Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER,
                        Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
                        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
                        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true;
                default -> false;
            };
            if (keep) {
                sb.appendCodePoint(cp);
                count++;
            }
        }
        return sb.length() == 0 ? "project" : sb.toString();
    }

    public boolean isRemote(Project project) {
        return RepoType.of(project.getRepoType()) != RepoType.FILE_PATH;
    }

    /** FILE_PATH 仓库本地路径（普通路径或 file:// → 绝对规范路径，不检查存在性）。 */
    public Path repoPath(Project project) {
        String raw = project.getRepoUrl() == null ? "" : project.getRepoUrl().trim();
        Path path;
        if (raw.toLowerCase().startsWith("file:")) {
            try {
                path = Paths.get(URI.create(raw));
            } catch (Exception e) {
                String stripped = raw.replaceFirst("(?i)^file://", "").replaceFirst("(?i)^file:/", "/");
                path = Paths.get(stripped);
            }
        } else {
            path = Paths.get(raw);
        }
        return path.toAbsolutePath().normalize();
    }

    /** 工作空间路径：FILE_PATH=源路径；远程=&lt;root&gt;/&lt;id&gt;_&lt;cleanName20&gt;。 */
    public Path workspacePath(Project project) {
        return isRemote(project) ? workspaceRoot().resolve(workspaceDirName(project)) : repoPath(project);
    }

    /** 兼容旧签名（默认根 + 纯 id 子目录）；新代码一律用 workspacePath(Project)。 */
    @Deprecated
    public Path workspacePath(Long projectId) {
        return workspaceRoot().resolve(String.valueOf(projectId));
    }

    private String repoKey(Project project) {
        return "bare:" + project.getId();
    }

    private GitAuthSession open(String repoUrl, String repoType, Long credentialId) {
        return authProvider == null ? GitAuthSession.noop() : authProvider.open(repoUrl, repoType, credentialId);
    }

    private GitAuthSession open(Project project) {
        return authProvider == null ? GitAuthSession.noop() : authProvider.open(project);
    }

    /** 旧签名保持：FILE_PATH / 本地仓库校验，不解密凭证。 */
    public String lsRemote(String repoUrl) {
        GitResult result = runner.run(null, "lsremote:" + repoUrl, null, 30,
                "git", "ls-remote", repoUrl);
        if (!result.ok()) {
            throw ApiException.badRequest("仓库连接失败: "
                    + GitErrorMapper.describe(result, "FILE_PATH", List.of(), "仓库连接失败"));
        }
        return result.output();
    }

    /** 远程签名：带一次性认证材料执行 git ls-remote。 */
    public String lsRemote(String repoUrl, String repoType, Long credentialId) {
        try (GitAuthSession auth = open(repoUrl, repoType, credentialId)) {
            GitResult result = runner.run(null, "lsremote:" + repoUrl, null, null,
                    System.currentTimeMillis() + 30_000L, auth.env(),
                    "git", "ls-remote", repoUrl);
            if (!result.ok()) {
                throw ApiException.badRequest("仓库连接失败: "
                        + GitErrorMapper.describe(result, repoType, auth.secrets(), "仓库连接失败"));
            }
            return result.output();
        }
    }

    public void ensureBare(Project project) {
        if (!isRemote(project)) {
            return; // FILE_PATH 直连源路径，不建 bare
        }
        Path bare = barePath(project.getId());
        if (Files.exists(bare)) {
            return;
        }
        try (GitAuthSession auth = open(project)) {
            try {
                Files.createDirectories(bare.getParent());
                GitResult result = runner.run(null, repoKey(project), auth.env(), 0,
                        "git", "clone", "--bare", project.getRepoUrl(), bare.toString());
                if (!result.ok()) {
                    throw ApiException.badRequest("初始化 bare 缓存失败: "
                            + GitErrorMapper.describe(result, project.getRepoType(), auth.secrets(),
                            "初始化 bare 缓存失败"));
                }
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("创建 bare 缓存失败", e);
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    public void fetchPrune(Project project) {
        if (!isRemote(project)) {
            return; // FILE_PATH 不 fetch
        }
        ensureBare(project);
        try (GitAuthSession auth = open(project)) {
            GitResult result = runner.run(null, repoKey(project), auth.env(), 0,
                    "git", "--git-dir", barePath(project.getId()).toString(), "fetch", "--prune", "origin");
            if (!result.ok()) {
                throw ApiException.badRequest("fetch 失败: "
                        + GitErrorMapper.describe(result, project.getRepoType(), auth.secrets(), "fetch 失败"));
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    public List<BranchInfo> listBranches(Project project) {
        if (!isRemote(project)) {
            return listBranchesFilePath(project);
        }
        fetchPrune(project);
        GitResult result = runner.run(null, repoKey(project),
                "git", "--git-dir", barePath(project.getId()).toString(),
                "for-each-ref", "--format=%(refname:short)%09%(committerdate:unix)%09%(authorname)",
                "refs/heads");
        return parseBranchOutput(result);
    }

    /** FILE_PATH：直接读本地仓库 refs/heads，不 ensureBare/fetchPrune。 */
    private List<BranchInfo> listBranchesFilePath(Project project) {
        GitResult result = runner.run(null, "filepath:" + project.getId(),
                "git", "-C", repoPath(project).toString(),
                "for-each-ref", "--format=%(refname:short)%09%(committerdate:unix)%09%(authorname)",
                "refs/heads");
        return parseBranchOutput(result);
    }

    private List<BranchInfo> parseBranchOutput(GitResult result) {
        ZoneId zone = ZoneId.of(props.getScheduler().getTimezone());
        String prefix = props.getMerge().getBranchPrefix();
        List<BranchInfo> branches = new ArrayList<>();
        for (BranchRef ref : parseAllRefs(result)) {
            if (ref.name().startsWith(prefix)) {
                continue;
            }
            LocalDateTime time = LocalDateTime.ofInstant(Instant.ofEpochSecond(ref.commitEpoch()), zone);
            branches.add(new BranchInfo(ref.name(), ref.commitEpoch(), DISPLAY.format(time), ref.author()));
        }
        branches.sort(Comparator.comparingLong(BranchInfo::epochSeconds).reversed());
        return branches;
    }

    /** 全分支引用的原始信息（含自动分支）；commitEpoch 为秒级提交时间。 */
    public record BranchRef(String name, long commitEpoch, String author) {
    }

    /** 读取所有本地 refs/heads（含自动分支）；远程先 fetch --prune，FILE_PATH 直接读本地 refs。 */
    public List<BranchRef> listAllRefs(Project project) {
        if (!isRemote(project)) {
            return parseAllRefs(runner.run(null, "filepath:" + project.getId(),
                    "git", "-C", repoPath(project).toString(),
                    "for-each-ref", "--format=%(refname:short)%09%(committerdate:unix)%09%(authorname)",
                    "refs/heads"));
        }
        fetchPrune(project);
        return parseAllRefs(runner.run(null, repoKey(project),
                "git", "--git-dir", barePath(project.getId()).toString(),
                "for-each-ref", "--format=%(refname:short)%09%(committerdate:unix)%09%(authorname)",
                "refs/heads"));
    }

    /** 只读列出 refs（不 fetch、不改 bare）：用于清理 dry-run 预览；远程 bare 不存在时返回空。 */
    public List<BranchRef> listAllRefsReadOnly(Project project) {
        if (!isRemote(project)) {
            return listAllRefs(project);
        }
        Path bare = barePath(project.getId());
        if (!Files.exists(bare)) {
            return List.of();
        }
        return parseAllRefs(runner.run(null, repoKey(project),
                "git", "--git-dir", bare.toString(),
                "for-each-ref", "--format=%(refname:short)%09%(committerdate:unix)%09%(authorname)",
                "refs/heads"));
    }

    /** 仅返回自动分支前缀匹配的全分支引用（前缀来自 merge.branch-prefix）。 */
    public List<BranchRef> listAutoBranchRefs(Project project) {
        String prefix = props.getMerge().getBranchPrefix();
        return listAllRefs(project).stream()
                .filter(ref -> ref.name().startsWith(prefix))
                .toList();
    }

    private List<BranchRef> parseAllRefs(GitResult result) {
        if (!result.ok()) {
            throw ApiException.badRequest("读取分支失败: " + GitErrorMapper.trim(result.output()));
        }
        List<BranchRef> refs = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 2) {
                continue;
            }
            String name = parts[0];
            if (name.isBlank() || name.equals("HEAD")) {
                continue;
            }
            long epoch;
            try {
                epoch = Long.parseLong(parts[1].trim());
            } catch (Exception e) {
                epoch = 0;
            }
            String author = parts.length > 2 ? parts[2] : "";
            refs.add(new BranchRef(name, epoch, author));
        }
        refs.sort(Comparator.comparingLong(BranchRef::commitEpoch).reversed());
        return refs;
    }

    /** FILE_PATH 当前检出 HEAD 分支；detached/命令失败/远程项目返回 null。 */
    public String currentHeadBranch(Project project) {
        if (isRemote(project)) {
            return null;
        }
        GitResult result = runner.run(null, "filepath:" + project.getId(),
                "git", "-C", repoPath(project).toString(),
                "symbolic-ref", "--short", "HEAD");
        if (!result.ok()) {
            return null;
        }
        String branch = result.output().strip();
        return branch.isBlank() || branch.equals("HEAD") ? null : branch;
    }

    /** 删除远程分支（带认证环境，禁止 force），并清理 bare 跟踪 refs；FILE_PATH 不适用。 */
    public void deleteRemoteBranch(Project project, String branch) {
        String name = validateBranchName(branch);
        if (!isRemote(project)) {
            throw ApiException.badRequest("FILE_PATH 项目不适用远程分支删除，请使用本地分支删除");
        }
        fetchPrune(project);
        try (GitAuthSession auth = open(project)) {
            GitResult result = runner.run(null, repoKey(project), null, null,
                    System.currentTimeMillis() + 30_000L, auth.env(),
                    "git", "--git-dir", barePath(project.getId()).toString(),
                    "push", "origin", "--delete", name);
            if (!result.ok()) {
                throw ApiException.badRequest("删除远程分支失败: "
                        + GitErrorMapper.describe(result, project.getRepoType(), auth.secrets(),
                        "删除远程分支失败"));
            }
            String bare = barePath(project.getId()).toString();
            for (String ref : List.of("refs/heads/" + name,
                    "refs/one-build/targets/" + name,
                    "refs/one-build/remote-targets/" + name)) {
                runner.run(null, repoKey(project),
                        "git", "--git-dir", bare, "update-ref", "-d", ref);
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(Masking.mask(e.getMessage()));
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.badRequest("删除远程分支失败: "
                    + Masking.mask(GitErrorMapper.trim(e.getMessage())));
        }
    }

    /** FILE_PATH 本地强删分支；远程项目不适用。 */
    public void deleteLocalBranch(Project project, String branch) {
        String name = validateBranchName(branch);
        if (isRemote(project)) {
            throw ApiException.badRequest("远程项目不适用本地分支删除，请使用远程分支删除");
        }
        try {
            GitResult result = runner.run(null, "filepath:" + project.getId(),
                    "git", "-C", repoPath(project).toString(),
                    "branch", "-D", name);
            if (!result.ok()) {
                throw ApiException.badRequest("删除本地分支失败: "
                        + Masking.mask(GitErrorMapper.trim(result.output())));
            }
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.badRequest("删除本地分支失败: "
                    + Masking.mask(GitErrorMapper.trim(e.getMessage())));
        }
    }

    /** 分支名参数校验：禁止空、HEAD、选项前缀、危险 ref 字符，防止参数注入。 */
    private static String validateBranchName(String branch) {
        if (branch == null || branch.isBlank()) {
            throw ApiException.badRequest("分支名不能为空");
        }
        String name = branch.trim();
        if (name.startsWith("-") || name.equals("HEAD")) {
            throw ApiException.badRequest("非法的分支名: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c)
                    || c == '~' || c == '^' || c == ':' || c == '?' || c == '*'
                    || c == '[' || c == '\\') {
                throw ApiException.badRequest("非法的分支名: " + name);
            }
            if (c == '.' && i + 1 < name.length() && name.charAt(i + 1) == '.') {
                throw ApiException.badRequest("非法的分支名: " + name);
            }
            if (c == '@' && i + 1 < name.length() && name.charAt(i + 1) == '{') {
                throw ApiException.badRequest("非法的分支名: " + name);
            }
        }
        return name;
    }

    public boolean branchExists(Project project, String branch) {
        if (!isRemote(project)) {
            GitResult local = runner.run(null, "filepath:" + project.getId(),
                    "git", "-C", repoPath(project).toString(),
                    "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
            return local.ok();
        }
        fetchPrune(project);
        GitResult result = runner.run(null, repoKey(project),
                "git", "--git-dir", barePath(project.getId()).toString(),
                "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
        return result.ok();
    }

    public void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        List<Path> failed = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                deleteOne(path, failed);
            }
        } catch (Exception e) {
            log.warn("清理临时目录失败: {}", root, e);
            return;
        }
        if (!failed.isEmpty()) {
            List<Path> retryFailed = new ArrayList<>();
            for (Path path : failed) {
                deleteOne(path, retryFailed);
            }
            if (Files.exists(root)) {
                log.warn("清理临时目录未完全删除: {} (剩余 {} 项)", root, retryFailed.size());
            }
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
}
