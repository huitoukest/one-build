package com.onebuild.svn;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.BranchInfo;
import com.onebuild.git.GitAuthException;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import com.onebuild.repo.RepoMergeOutcome;
import com.onebuild.task.MergeTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SVN 全链路服务（Sprint 2.6）：CLI 校验、连通性、路径浏览、修订读取、合并/冲突/逐来源提交、
 * 持久工作副本准备、清理目标列表/删除与单步测试检出。
 */
@Service
public class SvnService {

    private static final Logger log = LoggerFactory.getLogger(SvnService.class);
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern COMMITTED_REVISION =
            Pattern.compile("Committed revision (\\d+)\\.", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROPERTY_CHANGE_LINE =
            Pattern.compile("(?m)^\\s*(?:Added|Deleted|Modified):\\s+(\\S+)\\s*$");
    private static final String MERGE_CREATE_MSG = "one-build: create target ";
    private static final String MERGE_BASE_MSG = "one-build: sync base ";
    private static final String MERGE_SOURCE_MSG = "one-build: merge ";

    private final AppProperties props;
    private final SvnCommandRunner runner;
    private final SvnAuthProvider authProvider;
    private final CredentialRepository credentialRepository;
    private final GitService gitService;
    private volatile String cachedCliValue;
    private volatile boolean cachedCliOk;

    public SvnService(AppProperties props, SvnCommandRunner runner, SvnAuthProvider authProvider,
                      CredentialRepository credentialRepository, GitService gitService) {
        this.props = props;
        this.runner = runner;
        this.authProvider = authProvider;
        this.credentialRepository = credentialRepository;
        this.gitService = gitService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void checkCliOnStartup() {
        if (!isCliAvailable()) {
            log.warn("未检测到 svn 命令行工具（one-build.svn.cli={}）；SVN 项目不可用，Git 功能不受影响。"
                    + "请安装 Subversion CLI >= 1.10（建议 1.14+，包含 svn/svnadmin/svnserve/svnlook）",
                    cli());
        } else {
            log.info("SVN CLI 可用: {}", cli());
        }
    }

    public String cli() {
        String value = props.getSvn() == null ? null : props.getSvn().getCli();
        return value == null || value.isBlank() ? "svn" : value.trim();
    }

    public boolean isCliAvailable() {
        String command = cli();
        if (command.equals(cachedCliValue) && cachedCliOk) {
            return true;
        }
        boolean ok = false;
        try {
            GitResult result = runner.run(null, "svn:cli", null, null,
                    System.currentTimeMillis() + 15_000L, Map.of(), null,
                    List.of(command, "--version", "--quiet"));
            String out = result.output() == null ? "" : result.output().trim();
            ok = result.ok() && out.matches("(?s).*\\d+\\.\\d+.*");
        } catch (Exception e) {
            ok = false;
        }
        cachedCliValue = command;
        cachedCliOk = ok;
        return ok;
    }

    /** 供测试重置 CLI 检测缓存。 */
    public void resetCliCache() {
        cachedCliValue = null;
        cachedCliOk = false;
    }

    public void requireCli() {
        if (!isCliAvailable()) {
            throw ApiException.badRequest("未检测到 svn 命令行工具（请安装 Subversion CLI ≥1.10 并确保 PATH 或 one-build.svn.cli 可执行）");
        }
    }

    // ------------------------------------------------------------------ 规则/连通性

    public void validateRules(String repoUrl, Long credentialId) {
        String url = SvnPaths.normalizeRepoUrl(repoUrl);
        if (url.matches(".*\\s.*")) {
            throw ApiException.badRequest("SVN 仓库地址不能包含空白字符");
        }
        String scheme = SvnPaths.schemeOf(url);
        if (!List.of("svn", "svn+ssh", "http", "https", "file").contains(scheme)) {
            throw ApiException.badRequest("SVN 仓库地址必须为 svn://、svn+ssh://、http(s):// 或 file:// 开头");
        }
        if (url.matches("(?i)^[a-z][a-z0-9+.-]*://[^/@\\s]*:[^/@\\s]*@.*")) {
            throw ApiException.badRequest("仓库地址禁止内嵌用户名/密码");
        }
        if ("file".equals(scheme)) {
            if (credentialId != null) {
                throw ApiException.badRequest("file:// 地址不支持凭证（请留空）");
            }
            return;
        }
        if ("svn+ssh".equals(scheme)) {
            if (credentialId == null) {
                throw ApiException.badRequest("svn+ssh 需要绑定 SSH_KEY 凭证");
            }
            Credential credential = credentialRepository.findById(credentialId)
                    .orElseThrow(() -> ApiException.badRequest("凭证不存在"));
            if (!"SSH_KEY".equals(credential.getAuthType())) {
                throw ApiException.badRequest("svn+ssh 需要绑定 SSH_KEY 凭证");
            }
            return;
        }
        if (credentialId != null) {
            Credential credential = credentialRepository.findById(credentialId)
                    .orElseThrow(() -> ApiException.badRequest("凭证不存在"));
            String authType = credential.getAuthType();
            if ("TOKEN".equals(authType)) {
                throw ApiException.badRequest("SVN 仅支持 USERNAME_PASSWORD 或 SSH_KEY 凭证（TOKEN 不适用）");
            }
            if (!"USERNAME_PASSWORD".equals(authType)) {
                throw ApiException.badRequest("SVN " + scheme + " 仅支持 USERNAME_PASSWORD 凭证（svn+ssh 用 SSH_KEY）");
            }
            if (credential.getUsername() == null || credential.getUsername().isBlank()) {
                throw ApiException.badRequest("USERNAME_PASSWORD 凭证的用户名不能为空");
            }
        }
    }

    public void validateConnection(String repoUrl, Long credentialId, String basePath) {
        requireCli();
        String url = SvnPaths.normalizeRepoUrl(repoUrl);
        try (SvnAuthSession session = openSession(url, credentialId)) {
            GitResult root = run(session, "svn:validate:" + url, null, null, 0L, null,
                    "info", "--xml", url);
            if (!root.ok()) {
                throw ApiException.badRequest("SVN 仓库连接失败: " + describe(session, root, "SVN 仓库连接失败"));
            }
            String rootUrl = firstXmlText(parseXml(root.output()), "root");
            if (rootUrl == null || !normalizeUrlForCompare(rootUrl).equals(normalizeUrlForCompare(url))) {
                throw ApiException.badRequest("SVN 仓库地址必须为仓库根 URL（实际根: "
                        + Masking.mask(rootUrl == null ? url : rootUrl) + "）");
            }
            if (basePath != null) {
                String path = SvnPaths.normalize(basePath);
                GitResult base = run(session, "svn:validate:" + url, null, null, 0L, null,
                        "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(url, path));
                if (!base.ok()) {
                    throw ApiException.badRequest("基准路径不存在或无法读取: " + path + "（"
                            + describe(session, base, "基准路径校验失败") + "）");
                }
                Document doc = parseXml(base.output());
                Element entry = firstElement(doc, "entry");
                if (entry != null && !"dir".equalsIgnoreCase(entry.getAttribute("kind"))) {
                    throw ApiException.badRequest("基准路径不是目录: " + path);
                }
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("SVN 仓库连接失败: " + Masking.mask(String.valueOf(e.getMessage())));
        }
    }

    public void testConnection(String repoUrl, Long credentialId) {
        validateRules(repoUrl, credentialId);
        validateConnection(repoUrl, credentialId, null);
    }

    private SvnAuthSession openSession(String repoUrl, Long credentialId) {
        try {
            return authProvider.open(repoUrl, credentialId);
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private SvnAuthSession openSession(Project project) {
        return openSession(project.getRepoUrl(), project.getCredentialId());
    }

    private static String normalizeUrlForCompare(String value) {
        String v = value == null ? "" : value.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    // ------------------------------------------------------------------ 路径浏览/元数据

    public List<SvnPathEntry> listEntries(Project project, String rawPath) {
        requireCli();
        String path = SvnPaths.normalizeBrowse(rawPath);
        ZoneId zone = zone();
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "list", "--xml", "--depth", "immediates", SvnPaths.joinUrl(project.getRepoUrl(), path));
            if (!result.ok()) {
                throw ApiException.badRequest("SVN 路径读取失败: " + describe(session, result, "SVN 路径读取失败"));
            }
            List<SvnPathEntry> entries = new ArrayList<>();
            NodeList nodes = parseXml(result.output()).getElementsByTagName("entry");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element entry = (Element) nodes.item(i);
                String name = childText(entry, "name");
                if (name == null || name.isBlank()) {
                    continue;
                }
                String kind = entry.getAttribute("kind");
                String childPath = "/".equals(path) ? "/" + name : path + "/" + name;
                long revision = 0L;
                String author = "";
                long epoch = 0L;
                NodeList commits = entry.getElementsByTagName("commit");
                if (commits.getLength() > 0) {
                    Element commit = (Element) commits.item(0);
                    try {
                        revision = Long.parseLong(commit.getAttribute("revision"));
                    } catch (Exception ignored) {
                    }
                    String a = childText(commit, "author");
                    if (a != null) {
                        author = a;
                    }
                    String date = childText(commit, "date");
                    epoch = parseEpoch(date);
                }
                entries.add(new SvnPathEntry(childPath, name, kind == null || kind.isBlank() ? "dir" : kind,
                        revision, author, epoch, formatEpoch(epoch, zone)));
            }
            entries.sort(Comparator.comparing(SvnPathEntry::name, String.CASE_INSENSITIVE_ORDER));
            return entries;
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("SVN 路径读取失败: " + Masking.mask(String.valueOf(e.getMessage())));
        }
    }

    /** 可选择的来源路径（branches-root 下直接子目录，排除基准路径与自动目标前缀目录）。 */
    public List<BranchInfo> listSourcePaths(Project project) {
        requireCli();
        String branchesRoot = SvnPaths.normalizeBranchesRoot(
                props.getSvn() == null ? null : props.getSvn().getBranchesRoot());
        String targetDir = SvnPaths.targetPrefixDir(branchesRoot, props.getMerge().getBranchPrefix());
        String base = safeNormalize(project.getBaseBranch());
        List<SvnPathEntry> entries;
        try {
            entries = listEntries(project, branchesRoot);
        } catch (ApiException e) {
            return List.of();
        }
        List<BranchInfo> result = new ArrayList<>();
        for (SvnPathEntry entry : entries) {
            if (!"dir".equalsIgnoreCase(entry.kind())) {
                continue;
            }
            String path = entry.path();
            if (path.equals(base)) {
                continue;
            }
            if (path.equals(targetDir) || path.startsWith(targetDir + "/")) {
                continue;
            }
            result.add(new BranchInfo(path, entry.epochSeconds(), entry.commitTime(), entry.author()));
        }
        result.sort(Comparator.comparingLong(BranchInfo::epochSeconds).reversed());
        return result;
    }

    public BranchInfo latestMeta(Project project, String rawPath) {
        String path = safeNormalize(rawPath);
        if (path == null) {
            return null;
        }
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(project.getRepoUrl(), path));
            if (!result.ok()) {
                return null;
            }
            Document doc = parseXml(result.output());
            Element entry = firstElement(doc, "entry");
            if (entry == null) {
                return null;
            }
            NodeList commits = entry.getElementsByTagName("commit");
            if (commits.getLength() == 0) {
                return new BranchInfo(path, 0L, null, null);
            }
            Element commit = (Element) commits.item(0);
            String author = childText(commit, "author");
            long epoch = parseEpoch(childText(commit, "date"));
            return new BranchInfo(path, epoch, formatEpoch(epoch, zone()), author == null ? "" : author);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean pathExists(Project project, String rawPath) {
        String path;
        try {
            path = SvnPaths.normalizeBrowse(rawPath);
        } catch (Exception e) {
            return false;
        }
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(project.getRepoUrl(), path));
            if (!result.ok()) {
                return false;
            }
            Element entry = firstElement(parseXml(result.output()), "entry");
            return entry != null && "dir".equalsIgnoreCase(entry.getAttribute("kind"));
        } catch (Exception e) {
            return false;
        }
    }

    public long resolvePathRevision(Project project, String rawPath) {
        String path = SvnPaths.normalizeBrowse(rawPath);
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(project.getRepoUrl(), path));
            if (!result.ok()) {
                throw ApiException.badRequest("SVN 路径不存在或无法读取: " + path + "（"
                        + describe(session, result, "SVN 路径不存在或无法读取") + "）");
            }
            return parseEntryRevision(parseXml(result.output()));
        }
    }

    public long headRevision(Project project) {
        return resolvePathRevision(project, "/");
    }

    public SvnRevision logRevision(Project project, long revision) {
        requireCli();
        if (revision <= 0) {
            return null;
        }
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "log", "--xml", "-v", "-r", String.valueOf(revision), project.getRepoUrl());
            if (!result.ok()) {
                throw ApiException.badRequest("读取 SVN 修订失败: "
                        + describe(session, result, "读取 SVN 修订失败"));
            }
            Document doc = parseXml(result.output());
            NodeList entries = doc.getElementsByTagName("logentry");
            if (entries.getLength() == 0) {
                return null;
            }
            Element entry = (Element) entries.item(0);
            long rev = revision;
            try {
                rev = Long.parseLong(entry.getAttribute("revision"));
            } catch (Exception ignored) {
            }
            String author = childText(entry, "author");
            long epoch = parseEpoch(childText(entry, "date"));
            String msg = childText(entry, "msg");
            List<SvnChangedPath> changedPaths = new ArrayList<>();
            NodeList paths = entry.getElementsByTagName("path");
            for (int i = 0; i < paths.getLength(); i++) {
                Element p = (Element) paths.item(i);
                String text = p.getTextContent();
                if (text == null || text.isBlank()) {
                    continue;
                }
                String normalized = text.trim().startsWith("/") ? text.trim() : "/" + text.trim();
                changedPaths.add(new SvnChangedPath(normalized, p.getAttribute("action"), p.getAttribute("kind")));
            }
            ZoneId zone = zone();
            return new SvnRevision(rev, author == null ? "" : author,
                    epoch > 0 ? LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), zone) : null,
                    msg == null ? "" : msg, changedPaths);
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("读取 SVN 修订失败: " + Masking.mask(String.valueOf(e.getMessage())));
        }
    }

    // ------------------------------------------------------------------ 合并/冲突/提交

    public String checkSummary(Project project, Long taskId, BooleanSupplier cancelCheck, long deadlineMillis) {
        requireCli();
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), taskId, cancelCheck, deadlineMillis, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.normalizeRepoUrl(project.getRepoUrl()));
            if (!result.ok()) {
                if (GitCommandRunner.isAborted(result)) {
                    return "SVN 检查中止";
                }
                throw ApiException.badRequest("SVN 仓库连接失败: "
                        + describe(session, result, "SVN 仓库连接失败"));
            }
            long head = parseEntryRevision(parseXml(result.output()));
            String base = SvnPaths.normalize(project.getBaseBranch());
            GitResult baseInfo = run(session, key(project), taskId, cancelCheck, deadlineMillis, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(project.getRepoUrl(), base));
            if (!baseInfo.ok()) {
                if (GitCommandRunner.isAborted(baseInfo)) {
                    return "SVN 检查中止";
                }
                throw ApiException.badRequest("基准路径不存在或无法读取: " + base + "（"
                        + describe(session, baseInfo, "基准路径校验失败") + "）");
            }
            return "SVN 仓库检查完成：基准路径 " + base + "（仓库修订 r" + head + "）";
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /**
     * SVN AUTO2：目标路径副本创建（如需）、基准同步、来源按 ASCII 升序 merge、
     * 冲突检测（svn status --xml）+ revert 不提交、逐来源提交保留前缀、重试基于 mergeinfo。
     */
    public RepoMergeOutcome mergeAndCommit(MergeTask task, Project project, List<String> sources,
                                           String rawTarget, BooleanSupplier cancelCheck,
                                           long deadlineMillis) {
        requireCli();
        StringBuilder logBuf = new StringBuilder();
        String base = SvnPaths.normalize(project.getBaseBranch());
        String target = SvnPaths.normalize(rawTarget);
        List<String> sorted = sources == null ? List.of() : sources.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(SvnPaths::normalize).distinct().sorted().toList();
        Path temp = gitService.home().resolve("tmp")
                .resolve("svn-merge-" + task.getId() + "-" + System.nanoTime());
        Long baseRevision = null;
        Long lastCommitted = null;
        SvnAuthSession session = null;
        try {
            session = openSession(project);
            String repoUrl = SvnPaths.normalizeRepoUrl(project.getRepoUrl());
            String key = key(project);
            // 基准路径与修订
            GitResult baseInfo = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                    "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(repoUrl, base));
            appendLog(logBuf, session, "svn info --xml -r HEAD <base>", baseInfo);
            if (!baseInfo.ok()) {
                if (GitCommandRunner.isAborted(baseInfo)) {
                    return failedOutcome(logBuf, base, target, baseRevision, lastCommitted, "任务已取消或整体超时");
                }
                return failedOutcome(logBuf, base, target, baseRevision, lastCommitted,
                        "基准路径不存在或无法读取: " + base + "（"
                                + describe(session, baseInfo, "基准路径校验失败") + "）");
            }
            baseRevision = parseEntryRevision(parseXml(baseInfo.output()));
            // 目标路径存在性与创建
            String targetUrl = SvnPaths.joinUrl(repoUrl, target);
            GitResult existing = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                    "info", "--xml", "-r", "HEAD", targetUrl);
            if (existing.ok()) {
                lastCommitted = parseEntryRevision(parseXml(existing.output()));
                logBuf.append("复用已有目标路径: ").append(target).append('\n');
            } else {
                if (GitCommandRunner.isAborted(existing)) {
                    return failedOutcome(logBuf, base, target, baseRevision, null, "任务已取消或整体超时");
                }
                // 确保目标父目录存在
                String parent = parentPath(target);
                if (parent != null) {
                    String parentUrl = SvnPaths.joinUrl(repoUrl, parent);
                    GitResult parentInfo = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                            "info", "--xml", "-r", "HEAD", parentUrl);
                    if (!parentInfo.ok()) {
                        GitResult mkdir = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                                "mkdir", "--parents", "-m",
                                MERGE_CREATE_MSG + parent + " (task " + task.getId() + ")", parentUrl);
                        appendLog(logBuf, session, "svn mkdir --parents <target-parent>", mkdir);
                        if (!mkdir.ok()) {
                            if (GitCommandRunner.isAborted(mkdir)) {
                                return failedOutcome(logBuf, base, target, baseRevision, null,
                                        "任务已取消或整体超时");
                            }
                            return failedOutcome(logBuf, base, target, baseRevision, null,
                                    "创建目标父目录失败: "
                                            + describe(session, mkdir, "创建目标父目录失败"));
                        }
                    }
                }
                GitResult copy = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                        "copy", "-r", String.valueOf(baseRevision), "-m",
                        MERGE_CREATE_MSG + target + " from " + base + " (task " + task.getId() + ")",
                        SvnPaths.joinUrl(repoUrl, base), targetUrl);
                appendLog(logBuf, session, "svn copy <base> <target>", copy);
                if (!copy.ok()) {
                    if (GitCommandRunner.isAborted(copy)) {
                        return failedOutcome(logBuf, base, target, baseRevision, null, "任务已取消或整体超时");
                    }
                    return failedOutcome(logBuf, base, target, baseRevision, null,
                            "创建目标路径失败: " + describe(session, copy, "创建目标路径失败"));
                }
                lastCommitted = parseCommittedRevision(copy.output());
                if (lastCommitted == null) {
                    lastCommitted = resolveTargetRevision(session, key, task.getId(), cancelCheck,
                            deadlineMillis, targetUrl);
                }
                logBuf.append("目标路径已创建: ").append(target).append(" @ r")
                        .append(lastCommitted).append('\n');
            }
            Files.createDirectories(temp.getParent());
            GitResult checkout = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                    "checkout", targetUrl, temp.toString());
            appendLog(logBuf, session, "svn checkout <target> <tmp>", checkout);
            if (!checkout.ok()) {
                if (GitCommandRunner.isAborted(checkout)) {
                    return failedOutcome(logBuf, base, target, baseRevision, lastCommitted, "任务已取消或整体超时");
                }
                return failedOutcome(logBuf, base, target, baseRevision, lastCommitted,
                        "检出目标路径失败: " + describe(session, checkout, "检出目标路径失败"));
            }
            // 1) 同步基准路径新提交（目标刚创建时通常无变化）
            RepoMergeOutcome baseMerge = mergeOne(session, key, task.getId(), cancelCheck, deadlineMillis,
                    logBuf, temp, base, SvnPaths.joinUrl(repoUrl, base), true, baseRevision,
                    target, targetUrl, lastCommitted);
            if (baseMerge != null) {
                return baseMerge;
            }
            lastCommitted = refreshCommittedFromLog(logBuf, lastCommitted);
            // 2) 逐个来源合并并逐来源提交（保留已合入前缀）
            for (String source : sorted) {
                if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                    return failedOutcome(logBuf, base, target, baseRevision, lastCommitted, "任务已取消或整体超时");
                }
                GitResult srcInfo = run(session, key, task.getId(), cancelCheck, deadlineMillis, null,
                        "info", "--xml", "-r", "HEAD", SvnPaths.joinUrl(repoUrl, source));
                if (!srcInfo.ok()) {
                    if (GitCommandRunner.isAborted(srcInfo)) {
                        return failedOutcome(logBuf, base, target, baseRevision, lastCommitted,
                                "任务已取消或整体超时");
                    }
                    return failedOutcome(logBuf, base, target, baseRevision, lastCommitted,
                            "来源路径不存在或无法读取: " + source + "（"
                                    + describe(session, srcInfo, "来源路径校验失败") + "）");
                }
                RepoMergeOutcome mergeOutcome = mergeOne(session, key, task.getId(), cancelCheck,
                        deadlineMillis, logBuf, temp, source, SvnPaths.joinUrl(repoUrl, source), false,
                        baseRevision, target, targetUrl, lastCommitted);
                if (mergeOutcome != null) {
                    return mergeOutcome;
                }
                Long updated = parseLastCommittedMarker(logBuf);
                if (updated != null) {
                    lastCommitted = updated;
                }
            }
            logBuf.append("合并完成: ").append(target).append(" @ r").append(lastCommitted).append('\n');
            return new RepoMergeOutcome(RepoMergeOutcome.Outcome.SUCCESS, target, List.of(), null,
                    baseRevision == null ? null : String.valueOf(baseRevision),
                    lastCommitted == null ? null : String.valueOf(lastCommitted),
                    baseRevision, lastCommitted, logBuf.toString());
        } catch (GitAuthException e) {
            return failedOutcome(logBuf, base, target, baseRevision, lastCommitted, e.getMessage());
        } catch (ApiException e) {
            return failedOutcome(logBuf, base, target, baseRevision, lastCommitted, e.getMessage());
        } catch (Exception e) {
            log.error("SVN 合并任务 {} 异常", task == null ? null : task.getId(), e);
            return failedOutcome(logBuf, base, target, baseRevision, lastCommitted,
                    "SVN 合并异常: " + Masking.mask(String.valueOf(e.getMessage())));
        } finally {
            if (session != null) {
                session.close();
            }
            gitService.deleteRecursively(temp);
        }
    }

    /**
     * 单次自动合并（基准同步或某个来源）；返回非 null 表示冲突/失败/取消需终止任务。
     * 成功时已提交（若有变化）并更新日志中的 LAST_COMMITTED 标记。
     */
    private RepoMergeOutcome mergeOne(SvnAuthSession session, String key, Long taskId,
                                      BooleanSupplier cancelCheck, long deadlineMillis, StringBuilder logBuf,
                                      Path wc, String sourcePath, String sourceUrl, boolean baseMerge,
                                      Long baseRevision, String target, String targetUrl, Long lastCommitted) {
        if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
            return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                    "任务已取消或整体超时");
        }
        GitResult merge = run(session, key, taskId, cancelCheck, deadlineMillis, null,
                "merge", "--accept", "postpone", sourceUrl, wc.toString());
        appendLog(logBuf, session, "svn merge --accept postpone <source> <tmp>", merge);
        if (GitCommandRunner.isAborted(merge)) {
            return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                    "任务已取消或整体超时");
        }
        StatusInfo status;
        try {
            status = status(session, key, taskId, cancelCheck, deadlineMillis, wc);
        } catch (Exception e) {
            return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                    "读取工作副本状态失败: " + Masking.mask(String.valueOf(e.getMessage())));
        }
        if (!status.conflicts().isEmpty()) {
            String message = (baseMerge ? "基准同步冲突" : "合并冲突") + ": " + sourcePath
                    + " 文件: " + String.join(", ", status.conflicts());
            // 回退未提交合并（不提交冲突内容/冲突标记，不解决冲突）
            GitResult revert = run(session, key, taskId, null, 0L, wc, "revert", "-R", wc.toString());
            appendLog(logBuf, session, "svn revert -R <tmp>", revert);
            logBuf.append("[CONFLICT] ").append(sourcePath).append('\n');
            logBuf.append("[PARTIAL] 目标路径保留此前已提交版本: ").append(target)
                    .append(lastCommitted == null ? "" : " @ r" + lastCommitted).append('\n');
            return new RepoMergeOutcome(RepoMergeOutcome.Outcome.CONFLICT, target,
                    List.copyOf(status.conflicts()), sourcePath,
                    baseRevision == null ? null : String.valueOf(baseRevision),
                    lastCommitted == null ? null : String.valueOf(lastCommitted),
                    baseRevision, lastCommitted, logBuf.toString() + "\n" + message);
        }
        if (!merge.ok()) {
            if (baseMerge) {
                return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                        "合并基准路径失败: " + describe(session, merge, "合并基准路径失败"));
            }
            return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                    "合并来源路径失败: " + describe(session, merge, "合并来源路径失败"));
        }
        if (!status.hasChanges()) {
            logBuf.append("已合入，跳过 ").append(sourcePath).append('\n');
            return null;
        }
        // 仅 svn:mergeinfo 属性变化（无内容/其他属性变化）视为已合入：回退且不产生空提交
        if (status.mergeinfoOnly()) {
            GitResult revert = run(session, key, taskId, null, 0L, wc,
                    "revert", "-R", wc.toString());
            appendLog(logBuf, session, "svn revert -R <tmp>", revert);
            logBuf.append("已合入，跳过 ").append(sourcePath).append('\n');
            return null;
        }
        String message = baseMerge
                ? MERGE_BASE_MSG + sourcePath + " into " + target + " (task " + taskId + ")"
                : MERGE_SOURCE_MSG + sourcePath + " into " + target + " (task " + taskId + ")";
        GitResult commit = run(session, key, taskId, cancelCheck, deadlineMillis, wc,
                "commit", "-m", message);
        appendLog(logBuf, session, "svn commit <tmp>", commit);
        if (!commit.ok()) {
            if (GitCommandRunner.isAborted(commit)) {
                return failedOutcome(logBuf, sourcePath, target, baseRevision, lastCommitted,
                        "任务已取消或整体超时");
            }
            return new RepoMergeOutcome(RepoMergeOutcome.Outcome.FAILED, target, List.of(), null,
                    baseRevision == null ? null : String.valueOf(baseRevision),
                    lastCommitted == null ? null : String.valueOf(lastCommitted),
                    baseRevision, lastCommitted,
                    logBuf.toString() + "\n提交失败: " + describe(session, commit, "提交目标路径失败"));
        }
        Long committed = parseCommittedRevision(commit.output());
        if (committed == null) {
            committed = resolveTargetRevision(session, key, taskId, cancelCheck, deadlineMillis, targetUrl);
        }
        if (committed != null) {
            logBuf.append("[LAST_COMMITTED] ").append(committed).append('\n');
            GitResult update = run(session, key, taskId, cancelCheck, deadlineMillis, wc,
                    "update", "--accept", "postpone", "-r", String.valueOf(committed), wc.toString());
            appendLog(logBuf, session, "svn update -r <committed> <tmp>", update);
            if (!update.ok() && !GitCommandRunner.isAborted(update)) {
                // 工作副本非致命；下一来源前若混合修订失败会在 merge 报错
                logBuf.append("[WARN] 提交后更新工作副本失败\n");
            }
        }
        logBuf.append("已提交 ").append(sourcePath).append(" -> ").append(target)
                .append(committed == null ? "" : " @ r" + committed).append('\n');
        return null;
    }

    private Long resolveTargetRevision(SvnAuthSession session, String key, Long taskId,
                                       BooleanSupplier cancelCheck, long deadlineMillis, String targetUrl) {
        GitResult info = run(session, key, taskId, cancelCheck, deadlineMillis, null,
                "info", "--xml", "-r", "HEAD", targetUrl);
        if (!info.ok()) {
            return null;
        }
        try {
            return parseEntryRevision(parseXml(info.output()));
        } catch (Exception e) {
            return null;
        }
    }

    private void appendLog(StringBuilder logBuf, SvnAuthSession session, String label, GitResult result) {
        logBuf.append("$ ").append(label).append(" -> exit ").append(result.exitCode()).append('\n');
        String clean = SvnErrorMapper.scrub(result.output(), session == null ? List.of() : session.secrets());
        if (clean != null && !clean.isBlank()) {
            logBuf.append(clean).append('\n');
        }
    }

    private RepoMergeOutcome failedOutcome(StringBuilder logBuf, String base, String target,
                                           Long baseRevision, Long lastCommitted, String message) {
        String safe = SvnErrorMapper.scrub(message, List.of());
        logBuf.append("[FAILED] ").append(safe).append('\n');
        return new RepoMergeOutcome(RepoMergeOutcome.Outcome.FAILED, target, List.of(), null,
                baseRevision == null ? null : String.valueOf(baseRevision),
                lastCommitted == null ? null : String.valueOf(lastCommitted),
                baseRevision, lastCommitted, logBuf.toString() + "\n" + safe);
    }

    private Long refreshCommittedFromLog(StringBuilder logBuf, Long current) {
        Long marker = parseLastCommittedMarker(logBuf);
        return marker != null ? marker : current;
    }

    private Long parseLastCommittedMarker(CharSequence log) {
        String text = log == null ? "" : log.toString();
        int idx = text.lastIndexOf("[LAST_COMMITTED] ");
        if (idx < 0) {
            return null;
        }
        String tail = text.substring(idx + "[LAST_COMMITTED] ".length());
        int nl = tail.indexOf('\n');
        String value = (nl >= 0 ? tail.substring(0, nl) : tail).trim();
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String parentPath(String path) {
        int idx = path.lastIndexOf('/');
        if (idx <= 0) {
            return null;
        }
        return path.substring(0, idx);
    }

    private Long parseCommittedRevision(String output) {
        if (output == null) {
            return null;
        }
        Matcher matcher = COMMITTED_REVISION.matcher(output);
        if (matcher.find()) {
            try {
                return Long.parseLong(matcher.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 工作副本/单步测试

    public Path prepareWorkspace(Project project, MergeTask task, String rawTarget, Long targetRevision,
                                 Long taskId, BooleanSupplier cancelCheck, long deadlineMillis) {
        requireCli();
        String target = SvnPaths.normalize(rawTarget);
        Path workspace = gitService.workspacePath(project);
        try (SvnAuthSession session = openSession(project)) {
            String key = key(project);
            String targetUrl = SvnPaths.joinUrl(project.getRepoUrl(), target);
            Long revision = targetRevision;
            if (revision == null) {
                GitResult info = run(session, key, taskId, cancelCheck, deadlineMillis, null,
                        "info", "--xml", "-r", "HEAD", targetUrl);
                if (!info.ok()) {
                    throw ApiException.badRequest("目标路径不存在或无法读取: " + target + "（"
                            + describe(session, info, "目标路径读取失败") + "）");
                }
                revision = parseEntryRevision(parseXml(info.output()));
            }
            try {
                Files.createDirectories(workspace.getParent());
            } catch (Exception e) {
                throw ApiException.badRequest("创建工作空间父目录失败: " + Masking.mask(String.valueOf(e.getMessage())));
            }
            if (!Files.isDirectory(workspace.resolve(".svn"))) {
                gitService.deleteRecursively(workspace);
                GitResult checkout = run(session, key, taskId, cancelCheck, deadlineMillis, null,
                        "checkout", "-r", String.valueOf(revision), targetUrl, workspace.toString());
                if (!checkout.ok()) {
                    if (GitCommandRunner.isAborted(checkout)) {
                        throw ApiException.badRequest("任务已取消或整体超时");
                    }
                    throw ApiException.badRequest("检出 SVN 工作副本失败: "
                            + describe(session, checkout, "检出 SVN 工作副本失败"));
                }
                return workspace;
            }
            // 已有工作副本：cleanup → revert → switch（目标变化）→ update → 清未版本控制项
            GitResult cleanup = run(session, key, taskId, cancelCheck, deadlineMillis, null,
                    "cleanup", workspace.toString());
            appendWarnOnly("cleanup", cleanup);
            GitResult revert = run(session, key, taskId, cancelCheck, deadlineMillis, workspace,
                    "revert", "-R", workspace.toString());
            if (!revert.ok()) {
                if (GitCommandRunner.isAborted(revert)) {
                    throw ApiException.badRequest("任务已取消或整体超时");
                }
                throw ApiException.badRequest("还原 SVN 工作副本失败: "
                        + describe(session, revert, "还原 SVN 工作副本失败"));
            }
            String currentUrl = workCopyUrl(session, key, taskId, cancelCheck, deadlineMillis, workspace);
            if (currentUrl != null && !normalizeUrlForCompare(currentUrl).equals(normalizeUrlForCompare(targetUrl))) {
                GitResult switched = run(session, key, taskId, cancelCheck, deadlineMillis, workspace,
                        "switch", "--ignore-ancestry", "--accept", "postpone", targetUrl, workspace.toString());
                if (!switched.ok()) {
                    if (GitCommandRunner.isAborted(switched)) {
                        throw ApiException.badRequest("任务已取消或整体超时");
                    }
                    throw ApiException.badRequest("切换 SVN 工作副本路径失败: "
                            + describe(session, switched, "切换 SVN 工作副本路径失败"));
                }
            }
            GitResult update = run(session, key, taskId, cancelCheck, deadlineMillis, workspace,
                    "update", "--accept", "postpone", "-r", String.valueOf(revision), workspace.toString());
            if (!update.ok()) {
                if (GitCommandRunner.isAborted(update)) {
                    throw ApiException.badRequest("任务已取消或整体超时");
                }
                throw ApiException.badRequest("更新 SVN 工作副本失败: "
                        + describe(session, update, "更新 SVN 工作副本失败"));
            }
            StatusInfo status = status(session, key, taskId, cancelCheck, deadlineMillis, workspace);
            if (!status.conflicts().isEmpty()) {
                run(session, key, taskId, null, 0L, workspace, "revert", "-R", workspace.toString());
                throw ApiException.badRequest("SVN 工作副本更新出现冲突，已回退: "
                        + String.join(", ", status.conflicts()));
            }
            deleteUnversioned(workspace, status.unversioned(), status.ignored());
            run(session, key, taskId, cancelCheck, deadlineMillis, null, "cleanup", workspace.toString());
            return workspace;
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private void appendWarnOnly(String label, GitResult result) {
        if (!result.ok()) {
            log.warn("SVN {} 返回非 0（继续尝试后续步骤）: {}", label, result.exitCode());
        }
    }

    private String workCopyUrl(SvnAuthSession session, String key, Long taskId,
                               BooleanSupplier cancelCheck, long deadlineMillis, Path workspace) {
        GitResult info = run(session, key, taskId, cancelCheck, deadlineMillis, workspace,
                "info", "--xml", workspace.toString());
        if (!info.ok()) {
            return null;
        }
        try {
            return firstXmlText(parseXml(info.output()), "url");
        } catch (Exception e) {
            return null;
        }
    }

    private void deleteUnversioned(Path wc, List<String> unversioned, List<String> ignored) {
        List<Path> ignoredAbs = new ArrayList<>();
        for (String raw : ignored) {
            Path p = resolveEntry(wc, raw);
            if (p != null) {
                ignoredAbs.add(p.toAbsolutePath().normalize());
            }
        }
        List<Path> targets = new ArrayList<>();
        for (String raw : unversioned) {
            Path p = resolveEntry(wc, raw);
            if (p != null) {
                targets.add(p.toAbsolutePath().normalize());
            }
        }
        targets.sort(Comparator.comparingInt((Path p) -> p.getNameCount()).reversed());
        Path wcAbs = wc.toAbsolutePath().normalize();
        for (Path path : targets) {
            if (!path.startsWith(wcAbs) || path.toString().replace('\\', '/').contains("/.svn")) {
                continue;
            }
            boolean containsIgnored = false;
            for (Path ig : ignoredAbs) {
                if (ig.startsWith(path)) {
                    containsIgnored = true;
                    break;
                }
            }
            if (containsIgnored) {
                continue;
            }
            deleteRecursively(path);
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 单步测试临时检出基准路径（调用方负责 finally 删除 temp）。 */
    public void checkoutBaseForTest(Project project, Path temp) {
        requireCli();
        String base = SvnPaths.normalize(project.getBaseBranch());
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "checkout", SvnPaths.joinUrl(project.getRepoUrl(), base), temp.toString());
            if (!result.ok()) {
                throw ApiException.badRequest("检出 SVN 基准路径失败: "
                        + describe(session, result, "检出 SVN 基准路径失败"));
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 清理

    public List<GitService.BranchRef> listAutoTargets(Project project, boolean readOnly) {
        requireCli();
        String branchesRoot = SvnPaths.normalizeBranchesRoot(
                props.getSvn() == null ? null : props.getSvn().getBranchesRoot());
        String targetDir = SvnPaths.targetPrefixDir(branchesRoot, props.getMerge().getBranchPrefix());
        ZoneId zone = zone();
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "list", "--xml", "--depth", "immediates",
                    SvnPaths.joinUrl(project.getRepoUrl(), targetDir));
            if (!result.ok()) {
                return List.of();
            }
            List<GitService.BranchRef> refs = new ArrayList<>();
            NodeList nodes = parseXml(result.output()).getElementsByTagName("entry");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element entry = (Element) nodes.item(i);
                String kind = entry.getAttribute("kind");
                if (kind != null && !kind.isBlank() && !"dir".equalsIgnoreCase(kind)) {
                    continue;
                }
                String name = childText(entry, "name");
                if (name == null || name.isBlank()) {
                    continue;
                }
                long epoch = 0L;
                String author = "";
                NodeList commits = entry.getElementsByTagName("commit");
                if (commits.getLength() > 0) {
                    Element commit = (Element) commits.item(0);
                    String a = childText(commit, "author");
                    if (a != null) {
                        author = a;
                    }
                    epoch = parseEpoch(childText(commit, "date"));
                }
                refs.add(new GitService.BranchRef(targetDir + "/" + name, epoch, author));
            }
            return refs;
        } catch (Exception e) {
            log.debug("列举 SVN 自动目标路径失败（忽略）: {}", e.getMessage());
            return List.of();
        }
    }

    public void deleteTargetPath(Project project, String rawTarget) {
        requireCli();
        String target = SvnPaths.normalize(rawTarget);
        try (SvnAuthSession session = openSession(project)) {
            GitResult result = run(session, key(project), null, null, 0L, null,
                    "delete", "-m", "one-build cleanup: delete " + target,
                    SvnPaths.joinUrl(project.getRepoUrl(), target));
            if (!result.ok()) {
                throw ApiException.badRequest("删除 SVN 目标路径失败: "
                        + describe(session, result, "删除 SVN 目标路径失败"));
            }
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 状态/XML/工具

    public record StatusInfo(List<String> conflicts, List<String> unversioned, List<String> ignored,
                             boolean hasChanges, boolean mergeinfoOnly) {
    }

    private StatusInfo status(SvnAuthSession session, String key, Long taskId, BooleanSupplier cancelCheck,
                              long deadlineMillis, Path wc) {
        GitResult result = run(session, key, taskId, cancelCheck, deadlineMillis, wc,
                "status", "--xml", "--no-ignore", "--ignore-externals", wc.toString());
        if (GitCommandRunner.isAborted(result)) {
            throw ApiException.badRequest("任务已取消或整体超时");
        }
        if (!result.ok()) {
            throw ApiException.badRequest("读取 SVN 状态失败: " + describe(session, result, "读取 SVN 状态失败"));
        }
        List<String> conflicts = new ArrayList<>();
        List<String> unversioned = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        boolean contentChanges = false;
        boolean propChanges = false;
        try {
            Document doc = parseXml(result.output());
            NodeList entries = doc.getElementsByTagName("entry");
            for (int i = 0; i < entries.getLength(); i++) {
                Element entry = (Element) entries.item(i);
                String rawPath = entry.getAttribute("path");
                if (rawPath == null || rawPath.isBlank()) {
                    continue;
                }
                NodeList statuses = entry.getElementsByTagName("wc-status");
                if (statuses.getLength() == 0) {
                    continue;
                }
                Element wcStatus = (Element) statuses.item(0);
                String item = wcStatus.getAttribute("item");
                String propsAttr = wcStatus.getAttribute("props");
                String tree = wcStatus.getAttribute("tree-conflicted");
                boolean conflicted = "conflicted".equalsIgnoreCase(item)
                        || "conflicted".equalsIgnoreCase(propsAttr)
                        || "true".equalsIgnoreCase(tree);
                if (conflicted) {
                    conflicts.add(displayPath(wc, rawPath));
                    contentChanges = true;
                } else if ("unversioned".equalsIgnoreCase(item)) {
                    unversioned.add(rawPath);
                } else if ("ignored".equalsIgnoreCase(item)) {
                    ignored.add(rawPath);
                } else {
                    if (isChangedItem(item)) {
                        contentChanges = true;
                    }
                    if (isChangedProp(propsAttr)) {
                        propChanges = true;
                    }
                }
            }
        } catch (Exception e) {
            throw new ApiException(500, "SVN_STATUS_PARSE", "解析 SVN 状态失败: " + Masking.mask(e.getMessage()), null);
        }
        boolean changes = contentChanges || propChanges;
        boolean mergeinfoOnly = false;
        if (changes && !contentChanges && propChanges && conflicts.isEmpty()) {
            mergeinfoOnly = onlyMergeinfoPropertyChanges(session, key, taskId, cancelCheck, deadlineMillis, wc);
        }
        return new StatusInfo(List.copyOf(conflicts), List.copyOf(unversioned), List.copyOf(ignored),
                changes, mergeinfoOnly);
    }

    /** 属性改动是否仅包含 svn:mergeinfo（用于跳过已合入来源并回退无意义属性变更）。 */
    private boolean onlyMergeinfoPropertyChanges(SvnAuthSession session, String key, Long taskId,
                                                 BooleanSupplier cancelCheck, long deadlineMillis, Path wc) {
        GitResult diff = run(session, key, taskId, cancelCheck, deadlineMillis, wc,
                "diff", "--properties-only", "--depth", "infinity", wc.toString());
        if (!diff.ok()) {
            return false;
        }
        Matcher matcher = PROPERTY_CHANGE_LINE.matcher(diff.output() == null ? "" : diff.output());
        boolean found = false;
        while (matcher.find()) {
            if (!"svn:mergeinfo".equals(matcher.group(1))) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean isChangedItem(String item) {
        if (item == null || item.isBlank()) {
            return false;
        }
        String v = item.toLowerCase(Locale.ROOT);
        return v.equals("modified") || v.equals("added") || v.equals("deleted") || v.equals("replaced")
                || v.equals("conflicted") || v.equals("obstructed");
    }

    private static boolean isChangedProp(String props) {
        if (props == null || props.isBlank()) {
            return false;
        }
        String v = props.toLowerCase(Locale.ROOT);
        return v.equals("modified") || v.equals("conflicted");
    }

    private static Path resolveEntry(Path wc, String rawPath) {
        try {
            Path p = Paths.get(rawPath);
            if (p.isAbsolute()) {
                return p.normalize();
            }
            return wc.resolve(rawPath).normalize();
        } catch (Exception e) {
            return null;
        }
    }

    private static String displayPath(Path wc, String rawPath) {
        Path p = resolveEntry(wc, rawPath);
        if (p == null) {
            return rawPath;
        }
        try {
            Path wcAbs = wc.toAbsolutePath().normalize();
            Path pAbs = p.toAbsolutePath().normalize();
            if (pAbs.startsWith(wcAbs)) {
                String rel = wcAbs.relativize(pAbs).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (Exception ignored) {
        }
        return rawPath.replace('\\', '/');
    }

    private GitResult run(SvnAuthSession session, String repoKey, Long taskId, BooleanSupplier cancelCheck,
                          long deadlineMillis, Path workDir, String... args) {
        List<String> command = new ArrayList<>();
        command.add(cli());
        command.addAll(session.globalArgs());
        command.addAll(Arrays.asList(args));
        return runner.run(workDir, repoKey, taskId, cancelCheck, deadlineMillis,
                session.env(), session.stdinSecret(), command);
    }

    private String describe(SvnAuthSession session, GitResult result, String context) {
        return SvnErrorMapper.describe(result, session == null ? List.of() : session.secrets(), context);
    }

    private String key(Project project) {
        return "svn:" + (project == null || project.getId() == null ? "x" : project.getId());
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(props.getScheduler().getTimezone());
        } catch (Exception e) {
            return ZoneId.systemDefault();
        }
    }

    private static String safeNormalize(String raw) {
        try {
            return SvnPaths.normalize(raw);
        } catch (Exception e) {
            return raw == null ? null : raw.trim();
        }
    }

    private static long parseEpoch(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return 0L;
        }
        try {
            return Instant.parse(isoDate.trim()).getEpochSecond();
        } catch (Exception e) {
            return 0L;
        }
    }

    private String formatEpoch(long epoch, ZoneId zone) {
        if (epoch <= 0) {
            return "";
        }
        return DISPLAY.format(LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), zone));
    }

    private static Document parseXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                factory.setXIncludeAware(false);
                factory.setExpandEntityReferences(false);
            } catch (Exception ignored) {
            }
            return factory.newDocumentBuilder()
                    .parse(new InputSource(new StringReader(xml == null ? "" : xml)));
        } catch (Exception e) {
            throw new IllegalStateException("解析 SVN XML 输出失败: " + Masking.mask(String.valueOf(e.getMessage())), e);
        }
    }

    private static Element firstElement(Document doc, String tag) {
        NodeList list = doc.getElementsByTagName(tag);
        return list.getLength() > 0 ? (Element) list.item(0) : null;
    }

    private static String firstXmlText(Document doc, String tag) {
        Element el = firstElement(doc, tag);
        return el == null ? null : el.getTextContent();
    }

    private static String childText(Element parent, String tag) {
        if (parent == null) {
            return null;
        }
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) {
            return null;
        }
        String text = list.item(0).getTextContent();
        return text == null ? null : text.trim();
    }

    private static long parseEntryRevision(Document doc) {
        Element entry = firstElement(doc, "entry");
        if (entry == null) {
            throw new IllegalStateException("SVN info 缺少 entry");
        }
        String rev = entry.getAttribute("revision");
        if (rev != null && !rev.isBlank()) {
            try {
                return Long.parseLong(rev.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        NodeList commits = entry.getElementsByTagName("commit");
        if (commits.getLength() > 0) {
            String c = ((Element) commits.item(0)).getAttribute("revision");
            try {
                return Long.parseLong(c.trim());
            } catch (Exception ignored) {
            }
        }
        throw new IllegalStateException("SVN info 缺少 revision");
    }
}
