package com.onebuild.git;

import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 合并服务：AUTO2 本地合并（mergeLocal，本地落盘、不推远端）与 AUTO3 远端推送（pushRemote）。
 *
 * <p>seed 规则见 design §4.4：远程目标缓存 refs/one-build/targets/&lt;target&gt;；FILE_PATH 以普通 push
 * 写回源仓库目标分支，push 前若源仓库 HEAD 符号分支==目标则临时 update-ref --no-deref HEAD detach
 * （spike gate 验证可用，回退 checkout --detach），冲突/失败/未推进恢复符号 HEAD；禁 force。</p>
 */
@Service
public class MergeService {

    private static final Logger log = LoggerFactory.getLogger(MergeService.class);
    private static final String TARGET_CACHE_PREFIX = "refs/one-build/targets/";
    private static final String REMOTE_TARGET_PREFIX = "refs/one-build/remote-targets/";
    private static final String PUSH_SKIPPED_MARK = "跳过推送";

    private final AppProperties props;
    private final GitCommandRunner runner;
    private final GitService gitService;
    private final GitAuthProvider authProvider;

    /** 兼容旧测试构造：无认证提供者，本地仓库合并。 */
    public MergeService(AppProperties props, GitCommandRunner runner, GitService gitService) {
        this(props, runner, gitService, null);
    }

    @Autowired
    public MergeService(AppProperties props, GitCommandRunner runner, GitService gitService,
                        GitAuthProvider authProvider) {
        this.props = props;
        this.runner = runner;
        this.gitService = gitService;
        this.authProvider = authProvider;
    }

    private GitAuthSession open(Project project) {
        return authProvider == null ? GitAuthSession.noop() : authProvider.open(project);
    }

    /** 兼容旧签名：内部走 AUTO2 本地合并（不提前 pushCreate、不推远端）。 */
    public MergeOutcome merge(Long taskId, Project project, List<String> sources, String target) {
        return mergeLocal(taskId, project, sources, target, null, 0L);
    }

    /** 4 参便捷重载（无取消/超时检查）。 */
    public MergeOutcome mergeLocal(Long taskId, Project project, List<String> sources, String target) {
        return mergeLocal(taskId, project, sources, target, null, 0L);
    }

    public MergeOutcome merge(Long taskId, Project project, List<String> sources, String target,
                              BooleanSupplier cancelCheck, long deadlineMillis) {
        return mergeLocal(taskId, project, sources, target, cancelCheck, deadlineMillis);
    }

    /** AUTO2：临时克隆合并 + 本地落盘，绝不推送远端。 */
    public MergeOutcome mergeLocal(Long taskId, Project project, List<String> sources, String target,
                                   BooleanSupplier cancelCheck, long deadlineMillis) {
        String key = "git:" + project.getId();
        List<String> sorted = sources.stream().filter(s -> !s.isBlank()).distinct().sorted().toList();
        Path temp = Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve("tmp").resolve("merge-" + taskId + "-" + System.nanoTime());
        StringBuilder logBuf = new StringBuilder();
        boolean remote = gitService.isRemote(project);
        GitAuthSession auth;
        try {
            auth = open(project);
        } catch (GitAuthException e) {
            gitService.deleteRecursively(temp);
            return failed(logBuf, e.getMessage(), List.of());
        }
        try (auth) {
            Map<String, String> env = auth.env();
            Files.createDirectories(temp.getParent());
            GitResult clone = runner.run(null, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "clone", project.getRepoUrl(), temp.toString());
            append(logBuf, clone, auth.secrets());
            if (!clone.ok()) {
                return failed(logBuf, describe(clone, project, auth, "克隆仓库失败"), auth.secrets());
            }
            GitResult fetch = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "fetch", "--prune", "origin");
            append(logBuf, fetch, auth.secrets());
            if (!fetch.ok()) {
                return failed(logBuf, describe(fetch, project, auth, "fetch 失败"), auth.secrets());
            }
            String baseRef = "origin/" + project.getBaseBranch();
            if (revParseExit(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    baseRef + "^{commit}") != 0) {
                return failed(logBuf, "基准分支不存在: " + project.getBaseBranch(), auth.secrets());
            }
            String seedRef = chooseSeedRef(project, temp, key, taskId, cancelCheck, deadlineMillis,
                    env, target, remote);
            GitResult checkout = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "checkout", "-B", target, seedRef);
            append(logBuf, checkout, auth.secrets());
            if (!checkout.ok()) {
                return failed(logBuf, describe(checkout, project, auth, "检出目标分支失败"), auth.secrets());
            }
            String baseSha = revParse(temp, key, taskId, cancelCheck, deadlineMillis, env, baseRef);
            String remoteTargetSha = null;
            if (remote) {
                String remoteRef = "origin/" + target;
                if (revParseExit(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        remoteRef + "^{commit}") == 0) {
                    remoteTargetSha = revParse(temp, key, taskId, cancelCheck, deadlineMillis, env, remoteRef);
                }
            }
            if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "merge-base", "--is-ancestor", baseRef, "HEAD").exitCode() != 0) {
                GitResult mergeBase = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "merge", "--no-edit", baseRef);
                append(logBuf, mergeBase, auth.secrets());
                if (!mergeBase.ok()) {
                    List<String> files = conflictFiles(temp, key, taskId, cancelCheck, deadlineMillis, env);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env, "git", "merge", "--abort");
                    return conflictPreserve(logBuf, project, temp, key, taskId, cancelCheck, deadlineMillis,
                            env, auth, target, remote, baseSha, project.getBaseBranch(), files,
                            remoteTargetSha);
                }
            }
            for (String source : sorted) {
                if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                    return failed(logBuf, "任务已取消或整体超时", auth.secrets());
                }
                String ref = "origin/" + source;
                if (revParseExit(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        ref + "^{commit}") != 0) {
                    return failed(logBuf, "来源分支不存在: " + source, auth.secrets());
                }
                if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "merge-base", "--is-ancestor", ref, "HEAD").exitCode() == 0) {
                    append(logBuf, new GitResult(0, "已合入，跳过 " + source), auth.secrets());
                    continue;
                }
                GitResult merge = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "merge", "--no-edit", ref);
                append(logBuf, merge, auth.secrets());
                if (!merge.ok()) {
                    List<String> files = conflictFiles(temp, key, taskId, cancelCheck, deadlineMillis, env);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env, "git", "merge", "--abort");
                    return conflictPreserve(logBuf, project, temp, key, taskId, cancelCheck, deadlineMillis,
                            env, auth, target, remote, baseSha, source, files, remoteTargetSha);
                }
            }
            if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                return failed(logBuf, "任务已取消或整体超时", auth.secrets());
            }
            String autoSha = revParse(temp, key, taskId, cancelCheck, deadlineMillis, env, "HEAD");
            GitResult land = remote
                    ? landRemote(project, temp, key, taskId, cancelCheck, deadlineMillis, env, target,
                            remoteTargetSha)
                    : landFilePath(project, temp, key, taskId, cancelCheck, deadlineMillis, env, target, autoSha);
            append(logBuf, land, auth.secrets());
            if (!land.ok()) {
                String scrubbed = GitErrorMapper.scrub(land.output(), auth.secrets());
                String hint = scrubbed != null && scrubbed.contains("denyCurrentBranch")
                        ? "（目标分支为源仓库当前检出分支，请在源仓库切换到其他分支或调整 receive.denyCurrentBranch）"
                        : "";
                return failed(logBuf, "本地落盘失败" + hint, auth.secrets());
            }
            append(logBuf, new GitResult(0, "本地目标已更新: " + target), auth.secrets());
            return new MergeOutcome(MergeOutcome.Outcome.SUCCESS, target, List.of(), null,
                    baseSha, autoSha, logBuf.toString());
        } catch (Exception e) {
            log.error("合并任务 {} 异常", taskId, e);
            return failed(logBuf, "合并异常: " + Masking.mask(String.valueOf(e.getMessage())),
                    auth == null ? List.of() : auth.secrets());
        } finally {
            gitService.deleteRecursively(temp);
        }
    }

    /** AUTO3：从 bare 上把本地目标普通 push 到远端目标分支，禁 force，成功清缓存、失败保留。 */
    public GitResult pushRemote(Long taskId, Project project, String target,
                                BooleanSupplier cancelCheck, long deadlineMillis) {
        String key = "git:" + project.getId();
        Path bare = gitService.barePath(project.getId());
        String cacheRef = TARGET_CACHE_PREFIX + target;
        String remoteTargetRef = REMOTE_TARGET_PREFIX + target;
        GitResult check = runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                "git", "--git-dir", bare.toString(), "rev-parse", "--verify", "--quiet", cacheRef);
        if (!check.ok()) {
            return new GitResult(1, "本地目标提交不存在: " + target);
        }
        String cacheSha = firstLine(check.output());
        String remoteSha = bareRefSha(bare, key, taskId, cancelCheck, deadlineMillis, remoteTargetRef);
        if (!cacheSha.isBlank() && cacheSha.equals(remoteSha)) {
            // AUTO1/AUTO2 已拉取远端最新数据；合并结果与远端目标提交一致时不发起 push，直接清理本地缓存
            deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, cacheRef);
            deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, remoteTargetRef);
            return new GitResult(0, "目标分支与远端一致，" + PUSH_SKIPPED_MARK + ": " + target);
        }
        try (GitAuthSession auth = open(project)) {
            GitResult result = pushBareTarget(bare, key, taskId, cancelCheck, deadlineMillis,
                    auth.env(), target, cacheRef);
            if (result.ok()) {
                deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, cacheRef);
                deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, remoteTargetRef);
            }
            return result;
        } catch (GitAuthException e) {
            return new GitResult(1, e.getMessage());
        }
    }

    /** 从 bare 将本地目标引用普通 push 到远端目标分支（禁 force，push-option 非空时追加 -o）。 */
    private GitResult pushBareTarget(Path bare, String key, Long taskId,
                                     BooleanSupplier cancelCheck, long deadlineMillis,
                                     Map<String, String> env, String target, String cacheRef) {
        List<String> push = new ArrayList<>(List.of("git", "--git-dir", bare.toString(), "push"));
        String option = props.getGit().getPushOption();
        if (option != null && !option.isBlank()) {
            push.add("-o");
            push.add(option);
        }
        push.add("origin");
        push.add(cacheRef + ":refs/heads/" + target);
        return runner.run(null, key, taskId, cancelCheck, deadlineMillis, env,
                push.toArray(String[]::new));
    }

    /** 标记为跳过推送的 AUTO3 成功结果（日志与摘要据此区分普通推送）。 */
    public static boolean isPushSkipped(GitResult result) {
        return result != null && result.ok() && result.output() != null
                && result.output().contains(PUSH_SKIPPED_MARK);
    }

    /** design §4.4 seed 判定命令序列。 */
    private String chooseSeedRef(Project project, Path temp, String key, Long taskId,
                                 BooleanSupplier cancelCheck, long deadlineMillis, Map<String, String> env,
                                 String target, boolean remote) {
        if (!remote) {
            return revParseExit(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "origin/" + target + "^{commit}") == 0
                    ? "origin/" + target : "origin/" + project.getBaseBranch();
        }
        Path bare = gitService.barePath(project.getId());
        String cacheRef = "refs/one-build/targets/" + target;
        boolean hasLocal = runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                "git", "--git-dir", bare.toString(), "rev-parse", "--verify", "--quiet", cacheRef).exitCode() == 0;
        if (hasLocal) {
            runner.run(temp, key, taskId, cancelCheck, deadlineMillis, Map.of(),
                    "git", "fetch", bare.toString(),
                    "+" + cacheRef + ":refs/one-build-local/" + target);
        }
        boolean hasRemote = revParseExit(temp, key, taskId, cancelCheck, deadlineMillis, env,
                "origin/" + target + "^{commit}") == 0;
        boolean localAheadOrEqual = false;
        if (hasLocal && hasRemote) {
            localAheadOrEqual = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "merge-base", "--is-ancestor", "origin/" + target,
                    "refs/one-build-local/" + target).exitCode() == 0;
        }
        boolean autoPushOn = !Boolean.FALSE.equals(project.getAutoPush());
        if (autoPushOn) {
            if (hasLocal && (!hasRemote || localAheadOrEqual)) {
                return "refs/one-build-local/" + target;
            }
            return hasRemote ? "origin/" + target : "origin/" + project.getBaseBranch();
        }
        if (hasLocal) {
            return "refs/one-build-local/" + target;
        }
        return hasRemote ? "origin/" + target : "origin/" + project.getBaseBranch();
    }

    /** 远程：普通本地 push 到 bare 命名空间 refs/one-build/targets/&lt;target&gt;（无认证、无 force）。 */
    private GitResult landRemote(Project project, Path temp, String key, Long taskId,
                                 BooleanSupplier cancelCheck, long deadlineMillis,
                                 Map<String, String> env, String target, String remoteTargetSha) {
        Path bare = gitService.barePath(project.getId());
        if (!Files.exists(bare)) {
            gitService.ensureBare(project);
        }
        GitResult push = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, Map.of(),
                "git", "push", bare.toString(), "HEAD:refs/one-build/targets/" + target);
        if (push.ok()) {
            String remoteTargetRef = REMOTE_TARGET_PREFIX + target;
            if (remoteTargetSha == null || remoteTargetSha.isBlank()) {
                deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, remoteTargetRef);
            } else {
                runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                        "git", "--git-dir", bare.toString(), "update-ref", remoteTargetRef, remoteTargetSha);
            }
        }
        return push;
    }

    /** 记录本次 AUTO2 拉取到的远端目标分支提交（用于 AUTO3 无变化跳过推送）。 */
    private String bareRefSha(Path bare, String key, Long taskId, BooleanSupplier cancelCheck,
                              long deadlineMillis, String ref) {
        GitResult result = runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                "git", "--git-dir", bare.toString(), "rev-parse", "--verify", "--quiet", ref);
        return result.ok() ? firstLine(result.output()) : "";
    }

    private void deleteBareRef(Path bare, String key, Long taskId, BooleanSupplier cancelCheck,
                               long deadlineMillis, String ref) {
        runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                "git", "--git-dir", bare.toString(), "update-ref", "-d", ref);
    }

    private String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return text.strip().split("\n")[0].strip();
    }

    /** FILE_PATH：push 前 HEAD detach（spike 结论），普通 push 回源仓库；冲突/失败/未推进恢复符号 HEAD。 */
    private GitResult landFilePath(Project project, Path temp, String key, Long taskId,
                                   BooleanSupplier cancelCheck, long deadlineMillis,
                                   Map<String, String> env, String target, String autoSha) {
        Path repo = gitService.repoPath(project);
        String headBranch = symbolicHead(repo, key, taskId, cancelCheck, deadlineMillis);
        String want = "refs/heads/" + target;
        String savedSha = null;
        boolean detached = false;
        if (want.equals(headBranch)) {
            savedSha = revParse(repo, key, taskId, cancelCheck, deadlineMillis, env, "HEAD");
            GitResult update = runner.run(repo, key, taskId, cancelCheck, deadlineMillis,
                    "git", "update-ref", "--no-deref", "HEAD", savedSha);
            if (!update.ok()) {
                runner.run(repo, key, taskId, cancelCheck, deadlineMillis,
                        "git", "checkout", "--detach", savedSha); // spike 回退路径
            }
            detached = true;
        }
        GitResult push = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                "git", "push", repo.toString(), target);
        boolean advanced = push.ok() && savedSha != null
                && !savedSha.equals(revParse(repo, key, taskId, cancelCheck, deadlineMillis, env,
                        "refs/heads/" + target + "^{commit}"));
        if (detached && !advanced) {
            // 冲突/失败/未推进：恢复原符号 HEAD（保留现场）
            runner.run(repo, key, taskId, cancelCheck, deadlineMillis,
                    "git", "symbolic-ref", "HEAD", want);
        }
        return push;
    }

    private String symbolicHead(Path repo, String key, Long taskId,
                                BooleanSupplier cancelCheck, long deadlineMillis) {
        GitResult result = runner.run(repo, key, taskId, cancelCheck, deadlineMillis,
                "git", "symbolic-ref", "--quiet", "HEAD");
        return result.ok() ? result.output().trim() : "";
    }

    private int revParseExit(Path dir, String key, Long taskId, BooleanSupplier cancelCheck,
                             long deadlineMillis, Map<String, String> env, String ref) {
        return runner.run(dir, key, taskId, cancelCheck, deadlineMillis, env,
                "git", "rev-parse", "--verify", "--quiet", ref).exitCode();
    }

    private String revParse(Path dir, String key, Long taskId, BooleanSupplier cancelCheck,
                            long deadlineMillis, Map<String, String> env, String ref) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis, env,
                "git", "rev-parse", ref);
        return result.ok() ? result.output().strip().split("\n")[0] : "";
    }

    private List<String> conflictFiles(Path dir, String key, Long taskId, BooleanSupplier cancelCheck,
                                       long deadlineMillis, Map<String, String> env) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis, env,
                "git", "diff", "--name-only", "--diff-filter=U");
        List<String> files = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            if (!line.isBlank()) {
                files.add(line.strip());
            }
        }
        return files;
    }

    private void append(StringBuilder logBuf, GitResult result, List<String> secrets) {
        logBuf.append("$ ").append(result.exitCode()).append('\n');
        if (result.output() != null && !result.output().isBlank()) {
            logBuf.append(GitErrorMapper.scrub(result.output(), secrets)).append('\n');
        }
    }

    private String describe(GitResult result, Project project, GitAuthSession auth, String context) {
        return GitErrorMapper.describe(result, project.getRepoType(), auth.secrets(), context);
    }

    /**
     * 冲突保留：冲突合并已 {@code --abort}，temp 的 HEAD 停在冲突分支之前（已合入基准与前序来源）。
     * 将该状态落盘到目标分支（远程项目写 bare 缓存并在 autoPush 开启时普通 push 到远端；
     * FILE_PATH 写回源仓库），并标记冲突分支。
     */
    private MergeOutcome conflictPreserve(StringBuilder logBuf, Project project, Path temp, String key,
                                          Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                                          Map<String, String> env, GitAuthSession auth, String target,
                                          boolean remote, String baseSha, String conflictBranch,
                                          List<String> files, String remoteTargetSha) {
        String partialSha = revParse(temp, key, taskId, cancelCheck, deadlineMillis, env, "HEAD");
        if (!partialSha.isBlank()) {
            GitResult land = remote
                    ? landRemote(project, temp, key, taskId, cancelCheck, deadlineMillis, env, target,
                            remoteTargetSha)
                    : landFilePath(project, temp, key, taskId, cancelCheck, deadlineMillis, env, target,
                            partialSha);
            append(logBuf, land, auth.secrets());
            if (land.ok()) {
                logBuf.append("[PARTIAL] 目标分支已保留冲突分支 ").append(conflictBranch)
                        .append(" 之前的版本: ").append(target).append(" @ ").append(partialSha).append('\n');
                if (remote && !Boolean.FALSE.equals(project.getAutoPush())) {
                    pushConflictPartial(project, key, taskId, cancelCheck, deadlineMillis, env, auth,
                            target, partialSha, remoteTargetSha, logBuf);
                } else if (remote) {
                    deleteBareRef(gitService.barePath(project.getId()), key, taskId, cancelCheck,
                            deadlineMillis, REMOTE_TARGET_PREFIX + target);
                }
            } else {
                logBuf.append("[WARN] 冲突前已合并状态落盘失败，保留冲突结果: ")
                        .append(conflictBranch).append('\n');
            }
        }
        logBuf.append("[CONFLICT] ").append(conflictBranch).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.CONFLICT, target, files, conflictBranch, baseSha,
                partialSha, logBuf.toString());
    }

    /** 冲突时远端同步：本地 bare 缓存保留，普通 push 冲突前已合并状态到远端目标并清理比对引用。 */
    private void pushConflictPartial(Project project, String key, Long taskId,
                                     BooleanSupplier cancelCheck, long deadlineMillis,
                                     Map<String, String> env, GitAuthSession auth, String target,
                                     String partialSha, String remoteTargetSha, StringBuilder logBuf) {
        Path bare = gitService.barePath(project.getId());
        String cacheRef = TARGET_CACHE_PREFIX + target;
        String remoteTargetRef = REMOTE_TARGET_PREFIX + target;
        try {
            if (!partialSha.isBlank() && partialSha.equals(remoteTargetSha)) {
                logBuf.append("[PARTIAL] 远端目标分支已处于冲突分支前版本，跳过推送: ")
                        .append(target).append('\n');
                return;
            }
            logBuf.append("推送冲突前已合并状态到远端: ").append(target).append('\n');
            GitResult push = pushBareTarget(bare, key, taskId, cancelCheck, deadlineMillis, env, target,
                    cacheRef);
            append(logBuf, push, auth.secrets());
            if (push.ok()) {
                logBuf.append("[PARTIAL] 远端目标分支已更新至冲突分支前版本: ")
                        .append(target).append(" @ ").append(partialSha).append('\n');
            } else {
                logBuf.append("[WARN] 冲突前已合并状态推送远端失败（本地 bare 缓存已保留）\n");
            }
        } finally {
            deleteBareRef(bare, key, taskId, cancelCheck, deadlineMillis, remoteTargetRef);
        }
    }

    private MergeOutcome failed(StringBuilder logBuf, String message, List<String> secrets) {
        String safe = GitErrorMapper.scrub(message, secrets);
        logBuf.append("[FAILED] ").append(safe).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.FAILED, null, List.of(), null, null, null,
                logBuf.toString() + "\n" + safe);
    }
}
