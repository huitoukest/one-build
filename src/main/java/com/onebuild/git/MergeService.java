package com.onebuild.git;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

@Service
public class MergeService {

    private static final Logger log = LoggerFactory.getLogger(MergeService.class);

    private final AppProperties props;
    private final GitCommandRunner runner;
    private final GitService gitService;

    public MergeService(AppProperties props, GitCommandRunner runner, GitService gitService) {
        this.props = props;
        this.runner = runner;
        this.gitService = gitService;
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
     * @param taskId 任务ID
     * @param project 项目
     * @param sources 来源分支
     * @param target 目标分支
     * @param cancelCheck 取消谓词，可为空
     * @param deadlineMillis 整体截止时间（Epoch 毫秒）
     * @return 合并结果
     */
    public MergeOutcome merge(Long taskId, Project project, List<String> sources, String target,
                              BooleanSupplier cancelCheck, long deadlineMillis) {
        String key = "git:" + project.getId();
        List<String> sorted = sources.stream().filter(s -> !s.isBlank()).distinct().sorted().toList();
        Path temp = Paths.get(props.getHome()).toAbsolutePath().normalize()
                .resolve("tmp").resolve("merge-" + taskId + "-" + System.nanoTime());
        StringBuilder logBuf = new StringBuilder();
        try {
            Files.createDirectories(temp.getParent());
            GitResult clone = runner.run(null, key, taskId, cancelCheck, deadlineMillis,
                    "git", "clone", project.getRepoUrl(), temp.toString());
            append(logBuf, clone);
            if (!clone.ok()) {
                return failed(logBuf, "克隆仓库失败");
            }
            GitResult fetch = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                    "git", "fetch", "--prune", "origin");
            append(logBuf, fetch);
            if (!fetch.ok()) {
                return failed(logBuf, "fetch 失败");
            }
            String baseRef = "origin/" + project.getBaseBranch();
            if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                    "git", "rev-parse", "--verify", "--quiet", baseRef).exitCode() != 0) {
                return failed(logBuf, "基准分支不存在: " + project.getBaseBranch());
            }
            boolean targetExists = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                    "git", "rev-parse", "--verify", "--quiet", "origin/" + target).exitCode() == 0;
            GitResult checkout;
            if (targetExists) {
                checkout = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "checkout", "-B", target, "origin/" + target);
            } else {
                checkout = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "checkout", "-B", target, baseRef);
            }
            append(logBuf, checkout);
            if (!checkout.ok()) {
                return failed(logBuf, "检出目标分支失败");
            }
            if (!targetExists) {
                GitResult pushCreate = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "push", "origin", target);
                append(logBuf, pushCreate);
                if (!pushCreate.ok()) {
                    return failed(logBuf, "创建目标分支失败");
                }
            }
            String baseSha = revParse(taskId, cancelCheck, deadlineMillis, temp, key, baseRef);
            if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                    "git", "merge-base", "--is-ancestor", baseRef, "HEAD").exitCode() != 0) {
                GitResult mergeBase = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "merge", "--no-edit", baseRef);
                append(logBuf, mergeBase);
                if (!mergeBase.ok()) {
                    List<String> files = conflictFiles(taskId, cancelCheck, deadlineMillis, temp, key);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, "git", "merge", "--abort");
                    return conflict(logBuf, project.getBaseBranch(), files, target, baseSha);
                }
            }
            for (String source : sorted) {
                if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                    return failed(logBuf, "任务已取消或整体超时");
                }
                String ref = "origin/" + source;
                if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "rev-parse", "--verify", "--quiet", ref).exitCode() != 0) {
                    return failed(logBuf, "来源分支不存在: " + source);
                }
                if (runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "merge-base", "--is-ancestor", ref, "HEAD").exitCode() == 0) {
                    append(logBuf, new GitResult(0, "已合入，跳过 " + source));
                    continue;
                }
                GitResult merge = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                        "git", "merge", "--no-edit", ref);
                append(logBuf, merge);
                if (!merge.ok()) {
                    List<String> files = conflictFiles(taskId, cancelCheck, deadlineMillis, temp, key);
                    runner.run(temp, key, taskId, cancelCheck, deadlineMillis, "git", "merge", "--abort");
                    return conflict(logBuf, source, files, target, baseSha);
                }
            }
            if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                return failed(logBuf, "任务已取消或整体超时");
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
            GitResult pushResult = runner.run(temp, key, taskId, cancelCheck, deadlineMillis,
                    push.toArray(String[]::new));
            append(logBuf, pushResult);
            if (!pushResult.ok()) {
                String hint = pushResult.output().contains("denyCurrentBranch")
                        ? "（目标分支为源仓库当前检出分支，请在源仓库切换到其他分支或调整 receive.denyCurrentBranch）"
                        : "";
                return failed(logBuf, "推送失败" + hint);
            }
            String autoSha = revParse(taskId, cancelCheck, deadlineMillis, temp, key, "HEAD");
            return new MergeOutcome(MergeOutcome.Outcome.SUCCESS, target, List.of(), null,
                    baseSha, autoSha, logBuf.toString());
        } catch (Exception e) {
            log.error("合并任务 {} 异常", taskId, e);
            return failed(logBuf, "合并异常: " + e.getMessage());
        } finally {
            gitService.deleteRecursively(temp);
        }
    }

    private String revParse(Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                            Path dir, String key, String ref) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis,
                "git", "rev-parse", ref);
        return result.ok() ? result.output().strip().split("\n")[0] : "";
    }

    private List<String> conflictFiles(Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                                       Path dir, String key) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis,
                "git", "diff", "--name-only", "--diff-filter=U");
        List<String> files = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            if (!line.isBlank()) {
                files.add(line.strip());
            }
        }
        return files;
    }

    private void append(StringBuilder logBuf, GitResult result) {
        logBuf.append("$ ").append(result.exitCode()).append('\n');
        if (result.output() != null && !result.output().isBlank()) {
            logBuf.append(result.output()).append('\n');
        }
    }

    private MergeOutcome failed(StringBuilder logBuf, String message) {
        logBuf.append("[FAILED] ").append(message).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.FAILED, null, List.of(), null, null, null,
                logBuf.toString() + "\n" + message);
    }

    private MergeOutcome conflict(StringBuilder logBuf, String branch, List<String> files,
                                  String target, String baseSha) {
        logBuf.append("[CONFLICT] ").append(branch).append('\n');
        return new MergeOutcome(MergeOutcome.Outcome.CONFLICT, target, files, branch, baseSha, null,
                logBuf.toString());
    }
}
