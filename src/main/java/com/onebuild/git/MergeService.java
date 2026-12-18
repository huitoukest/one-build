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

@Service
public class MergeService {

    private static final Logger log = LoggerFactory.getLogger(MergeService.class);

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

    /**
     * 合并来源分支到目标分支（兼容原有签名）。
     *
     * @param taskId 任务ID
     * @param project 项目
     * @param sources 来源分支
     * @param target 目标分支
     * @return 合并结果
     */
    public MergeOutcome merge(Long taskId, Project project, List<String> sources, String target) {
        return merge(taskId, project, sources, target, null, 0L);
    }

    /**
     * 合并来源分支到目标分支，并在阶段内检查取消与整体超时。
     *
     * <p>整个合并（clone/fetch/merge/push）共用一次认证会话；所有输出经脱敏后写入
     * {@code MergeOutcome.log} 与失败消息；普通 push，禁止 --force/-f。
     */
    public MergeOutcome merge(Long taskId, Project project, List<String> sources, String target,
                              BooleanSupplier cancelCheck, long deadlineMillis) {
        String key = "git:" + project.getId();
        List<String> sorted = sources.stream().filter(s -> !s.isBlank()).distinct().sorted().toList();
        Path temp = Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve("tmp").resolve("merge-" + taskId + "-" + System.nanoTime());
        StringBuilder logBuf = new StringBuilder();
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
            if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "rev-parse", "--verify", "--quiet", baseRef).exitCode() != 0) {
                return failed(logBuf, "基准分支不存在: " + project.getBaseBranch(), auth.secrets());
            }
            boolean targetExists = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "rev-parse", "--verify", "--quiet", "origin/" + target).exitCode() == 0;
            GitResult checkout;
            if (targetExists) {
                checkout = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "checkout", "-B", target, "origin/" + target);
            } else {
                checkout = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "checkout", "-B", target, baseRef);
            }
            append(logBuf, checkout, auth.secrets());
            if (!checkout.ok()) {
                return failed(logBuf, describe(checkout, project, auth, "检出目标分支失败"), auth.secrets());
            }
            if (!targetExists) {
                GitResult pushCreate = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "push", "origin", target);
                append(logBuf, pushCreate, auth.secrets());
                if (!pushCreate.ok()) {
                    return failed(logBuf, describe(pushCreate, project, auth, "创建目标分支失败"),
                            auth.secrets());
                }
            }
            String baseSha = revParse(taskId, cancelCheck, deadlineMillis, temp, key, env, baseRef);
            if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    "git", "merge-base", "--is-ancestor", baseRef, "HEAD").exitCode() != 0) {
                GitResult mergeBase = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "merge", "--no-edit", baseRef);
                append(logBuf, mergeBase, auth.secrets());
                if (!mergeBase.ok()) {
                    List<String> files = conflictFiles(taskId, cancelCheck, deadlineMillis, temp, key, env);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env, "git", "merge", "--abort");
                    return conflict(logBuf, project.getBaseBranch(), files, target, baseSha);
                }
            }
            for (String source : sorted) {
                if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                    return failed(logBuf, "任务已取消或整体超时", auth.secrets());
                }
                String ref = "origin/" + source;
                if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                        "git", "rev-parse", "--verify", "--quiet", ref).exitCode() != 0) {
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
                    List<String> files = conflictFiles(taskId, cancelCheck, deadlineMillis, temp, key, env);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env, "git", "merge", "--abort");
                    return conflict(logBuf, source, files, target, baseSha);
                }
            }
            if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                return failed(logBuf, "任务已取消或整体超时", auth.secrets());
            }
            List<String> push = new ArrayList<>();
            push.add("git");
            push.add("push");
            String option = props.getGit().getPushOption();
            if (option != null && !option.isBlank()) {
                push.add("-o");
                push.add(option);
            }
            push.add("origin");
            push.add(target);
            GitResult pushResult = runner.run(temp, key, taskId, cancelCheck, deadlineMillis, env,
                    push.toArray(String[]::new));
            append(logBuf, pushResult, auth.secrets());
            if (!pushResult.ok()) {
                String scrubbed = GitErrorMapper.scrub(pushResult.output(), auth.secrets());
                String hint = scrubbed != null && scrubbed.contains("denyCurrentBranch")
                        ? "（目标分支为源仓库当前检出分支，请在源仓库切换到其他分支或调整 receive.denyCurrentBranch）"
                        : "";
                return failed(logBuf, "推送失败" + hint, auth.secrets());
            }
            String autoSha = revParse(taskId, cancelCheck, deadlineMillis, temp, key, env, "HEAD");
            return new MergeOutcome(MergeOutcome.Outcome.SUCCESS, target, List.of(), null,
                    baseSha, autoSha, logBuf.toString());
        } catch (Exception e) {
            log.error("合并任务 {} 异常", taskId, e);
            return failed(logBuf, "合并异常: " + Masking.mask(String.valueOf(e.getMessage())), auth.secrets());
        } finally {
            gitService.deleteRecursively(temp);
        }
    }

    private String describe(GitResult result, Project project, GitAuthSession auth, String context) {
        return GitErrorMapper.describe(result, project.getRepoType(), auth.secrets(), context);
    }

    private String revParse(Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                            Path dir, String key, Map<String, String> env, String ref) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis, env,
                "git", "rev-parse", ref);
        return result.ok() ? result.output().strip().split("\n")[0] : "";
    }

    private List<String> conflictFiles(Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                                       Path dir, String key, Map<String, String> env) {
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

    private MergeOutcome failed(StringBuilder logBuf, String message, List<String> secrets) {
        String safe = GitErrorMapper.scrub(message, secrets);
        logBuf.append("[FAILED] ").append(safe).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.FAILED, null, List.of(), null, null, null,
                logBuf.toString() + "\n" + safe);
    }

    private MergeOutcome conflict(StringBuilder logBuf, String branch, List<String> files,
                                  String target, String baseSha) {
        logBuf.append("[CONFLICT] ").append(branch).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.CONFLICT, target, files, branch, baseSha, null,
                logBuf.toString());
    }
}
