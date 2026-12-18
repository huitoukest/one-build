package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

@Service
public class WorkspaceService {

    private final GitService gitService;
    private final GitCommandRunner runner;
    private final GitAuthProvider authProvider;

    /** 兼容旧测试构造：无认证提供者，本地仓库。 */
    public WorkspaceService(GitService gitService, GitCommandRunner runner) {
        this(gitService, runner, null);
    }

    @Autowired
    public WorkspaceService(GitService gitService, GitCommandRunner runner, GitAuthProvider authProvider) {
        this.gitService = gitService;
        this.runner = runner;
        this.authProvider = authProvider;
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
     * <p>整个准备过程共用一次认证会话；失败消息经 GitErrorMapper 分类并精确脱敏；
     * {@code clean -fd} 不加 {@code -x}（保持现状）。
     */
    public Path prepare(Project project, String target, Long taskId, BooleanSupplier cancelCheck,
                        long deadlineMillis) {
        String key = "ws:" + project.getId();
        Path workspace = gitService.workspacePath(project.getId());
        GitAuthSession auth = authProvider == null ? GitAuthSession.noop() : authProvider.open(project);
        try (auth) {
            Map<String, String> env = auth.env();
            if (!Files.exists(workspace.resolve(".git"))) {
                gitService.deleteRecursively(workspace);
                Files.createDirectories(workspace.getParent());
                if (step(project, env, auth.secrets(), null, key, taskId, cancelCheck, deadlineMillis,
                        "初始化工作空间失败", "git", "clone", project.getRepoUrl(), workspace.toString())) {
                    return workspace;
                }
            }
            if (step(project, env, auth.secrets(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "fetch 失败", "git", "fetch", "--prune", "origin")) {
                return workspace;
            }
            if (step(project, env, auth.secrets(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "检出目标分支失败", "git", "checkout", "-B", target, "origin/" + target)) {
                return workspace;
            }
            if (step(project, env, auth.secrets(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "重置失败", "git", "reset", "--hard", "origin/" + target)) {
                return workspace;
            }
            if (step(project, env, auth.secrets(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "清理失败", "git", "clean", "-fd")) {
                return workspace;
            }
            return workspace;
        } catch (ApiException e) {
            throw e;
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (Exception e) {
            throw new IllegalStateException("准备工作空间失败", e);
        }
    }

    private boolean step(Project project, Map<String, String> env, List<String> secrets, Path dir,
                         String key, Long taskId, BooleanSupplier cancelCheck, long deadlineMillis,
                         String message, String... command) {
        if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
            return true;
        }
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis, env, command);
        if (GitCommandRunner.isAborted(result)) {
            return true;
        }
        if (!result.ok()) {
            throw ApiException.badRequest(message + ": "
                    + GitErrorMapper.describe(result, project.getRepoType(), secrets, message));
        }
        return false;
    }
}
