package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.project.Project;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

@Service
public class WorkspaceService {

    private final GitService gitService;
    private final GitCommandRunner runner;

    public WorkspaceService(GitService gitService, GitCommandRunner runner) {
        this.gitService = gitService;
        this.runner = runner;
    }

    /**
     * 准备工作空间（兼容原有签名）。
     *
     * @param project 项目
     * @param target 目标分支
     * @return 工作空间路径
     */
    public Path prepare(Project project, String target) {
        return prepare(project, target, null, null, 0L);
    }

    /**
     * 准备工作空间，并在 clone/fetch/checkout/reset/clean 前检查取消与整体超时。
     *
     * @param project 项目
     * @param target 目标分支
     * @param taskId 任务ID，用于进程登记，可为空
     * @param cancelCheck 取消谓词，可为空
     * @param deadlineMillis 整体截止时间（Epoch 毫秒）
     * @return 工作空间路径
     */
    public Path prepare(Project project, String target, Long taskId, BooleanSupplier cancelCheck,
                        long deadlineMillis) {
        String key = "ws:" + project.getId();
        Path workspace = gitService.workspacePath(project.getId());
        try {
            if (!Files.exists(workspace.resolve(".git"))) {
                gitService.deleteRecursively(workspace);
                Files.createDirectories(workspace.getParent());
                if (step(null, key, taskId, cancelCheck, deadlineMillis, "初始化工作空间失败",
                        "git", "clone", project.getRepoUrl(), workspace.toString())) {
                    return workspace;
                }
            }
            if (step(workspace, key, taskId, cancelCheck, deadlineMillis, "fetch 失败",
                    "git", "fetch", "--prune", "origin")) {
                return workspace;
            }
            if (step(workspace, key, taskId, cancelCheck, deadlineMillis, "检出目标分支失败",
                    "git", "checkout", "-B", target, "origin/" + target)) {
                return workspace;
            }
            if (step(workspace, key, taskId, cancelCheck, deadlineMillis, "重置失败",
                    "git", "reset", "--hard", "origin/" + target)) {
                return workspace;
            }
            if (step(workspace, key, taskId, cancelCheck, deadlineMillis, "清理失败",
                    "git", "clean", "-fd")) {
                return workspace;
            }
            return workspace;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("准备工作空间失败", e);
        }
    }

    private boolean step(Path dir, String key, Long taskId, BooleanSupplier cancelCheck,
                         long deadlineMillis, String message, String... command) {
        if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
            return true;
        }
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis, command);
        if (GitCommandRunner.isAborted(result)) {
            return true;
        }
        if (!result.ok()) {
            throw ApiException.badRequest(message + ": " + result.output());
        }
        return false;
    }
}
