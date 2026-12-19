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

/**
 * 工作空间服务：AUTO1 检查/拉取（checkOrPull）与 AUTO2 准备（prepare）。
 *
 * <p>FILE_PATH 直连源路径（旧任务 A-1：checkout -f -B + reset --hard + clean -fd，无 -x、不 fetch、
 * non-bare 校验）；远程持久目录 &lt;root&gt;/&lt;id&gt;_&lt;cleanName20&gt;，目标提交优先本地目标缓存无认证 fetch。</p>
 */
@Service
public class WorkspaceService {

    private final GitService gitService;
    private final GitCommandRunner runner;
    private final GitAuthProvider authProvider;
    private final AppProperties props;

    /** 兼容旧测试构造：无认证提供者，本地仓库。 */
    public WorkspaceService(GitService gitService, GitCommandRunner runner) {
        this(gitService, runner, null, new AppProperties());
    }

    /** 兼容旧测试构造：带认证提供者。 */
    public WorkspaceService(GitService gitService, GitCommandRunner runner, GitAuthProvider authProvider) {
        this(gitService, runner, authProvider, new AppProperties());
    }

    @Autowired
    public WorkspaceService(GitService gitService, GitCommandRunner runner,
                            GitAuthProvider authProvider, AppProperties props) {
        this.gitService = gitService;
        this.runner = runner;
        this.authProvider = authProvider;
        this.props = props;
    }

    private GitAuthSession open(Project project) {
        return authProvider == null ? GitAuthSession.noop() : authProvider.open(project);
    }

    /** 兼容旧签名：等价 AUTO2 准备。 */
    public Path prepare(Project project, String target) {
        return prepare(project, target, null, null, 0L);
    }

    /**
     * AUTO1：FILE_PATH 校验源路径存在/目录/non-bare（不 fetch）；远程 bare fetch + 工作空间 clone/fetch。
     *
     * @return 工作空间路径（FILE_PATH=源路径；远程=持久目录）
     */
    public Path checkOrPull(Project project, Long taskId, BooleanSupplier cancelCheck,
                            long deadlineMillis) {
        String key = "ws:" + project.getId();
        if (!gitService.isRemote(project)) {
            return checkFilePath(project, key, taskId, cancelCheck, deadlineMillis);
        }
        Path workspace = gitService.workspacePath(project);
        try (GitAuthSession auth = open(project)) {
            Map<String, String> env = auth.env();
            gitService.fetchPrune(project);
            if (!Files.exists(workspace.resolve(".git"))) {
                gitService.deleteRecursively(workspace);
                Files.createDirectories(workspace.getParent());
                if (step(project, env, auth.secrets(), null, key, taskId, cancelCheck, deadlineMillis,
                        "初始化工作空间失败", "git", "clone", project.getRepoUrl(), workspace.toString())) {
                    return workspace;
                }
            }
            step(project, env, auth.secrets(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "fetch 失败", "git", "fetch", "--prune", "origin");
            return workspace;
        } catch (ApiException e) {
            throw e;
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (Exception e) {
            throw new IllegalStateException("拉取工作空间失败", e);
        }
    }

    /** AUTO2 准备：FILE_PATH 旧任务 A-1；远程从本地目标缓存无认证 fetch 或 origin 目标准备。 */
    public Path prepare(Project project, String target, Long taskId, BooleanSupplier cancelCheck,
                        long deadlineMillis) {
        String key = "ws:" + project.getId();
        if (!gitService.isRemote(project)) {
            return prepareFilePath(project, target, key, taskId, cancelCheck, deadlineMillis);
        }
        Path workspace = gitService.workspacePath(project);
        try (GitAuthSession auth = open(project)) {
            if (!Files.exists(workspace.resolve(".git"))) {
                // AUTO1 通常已 clone；此处兜底
                gitService.deleteRecursively(workspace);
                Files.createDirectories(workspace.getParent());
                step(project, auth.env(), auth.secrets(), null, key, taskId, cancelCheck, deadlineMillis,
                        "初始化工作空间失败", "git", "clone", project.getRepoUrl(), workspace.toString());
            }
            String targetSha = resolveRemoteTargetSha(project, workspace, target, key, taskId,
                    cancelCheck, deadlineMillis);
            step(project, Map.of(), List.of(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "检出目标分支失败", "git", "checkout", "-f", "-B", target, targetSha);
            step(project, Map.of(), List.of(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "重置失败", "git", "reset", "--hard", targetSha);
            step(project, Map.of(), List.of(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "清理失败", "git", "clean", "-fd"); // 无 -x，保留 ignored
            return workspace;
        } catch (ApiException e) {
            throw e;
        } catch (GitAuthException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (Exception e) {
            throw new IllegalStateException("准备工作空间失败", e);
        }
    }

    /** 远程目标提交解析：本地缓存（无认证）优先，否则 origin/&lt;target&gt; / origin/&lt;base&gt;。 */
    private String resolveRemoteTargetSha(Project project, Path workspace, String target, String key,
                                          Long taskId, BooleanSupplier cancelCheck, long deadlineMillis) {
        Path bare = gitService.barePath(project.getId());
        String cacheRef = "refs/one-build/targets/" + target;
        boolean hasLocal = runner.run(null, key, "git", "--git-dir", bare.toString(),
                "rev-parse", "--verify", "--quiet", cacheRef).exitCode() == 0;
        if (hasLocal) {
            step(project, Map.of(), List.of(), workspace, key, taskId, cancelCheck, deadlineMillis,
                    "同步本地目标失败", "git", "fetch", bare.toString(),
                    "+" + cacheRef + ":refs/one-build-sync/" + target);
            String sha = revParse(workspace, key, taskId, cancelCheck, deadlineMillis,
                    "refs/one-build-sync/" + target + "^{commit}");
            if (!sha.isBlank()) {
                return sha;
            }
        }
        String remoteSha = revParse(workspace, key, taskId, cancelCheck, deadlineMillis,
                "origin/" + target + "^{commit}");
        if (!remoteSha.isBlank()) {
            return remoteSha;
        }
        String baseSha = revParse(workspace, key, taskId, cancelCheck, deadlineMillis,
                "origin/" + project.getBaseBranch() + "^{commit}");
        if (!baseSha.isBlank()) {
            return baseSha;
        }
        throw ApiException.badRequest("目标分支不存在: " + target + "（本地缓存与远端均无）");
    }

    private Path checkFilePath(Project project, String key, Long taskId, BooleanSupplier cancelCheck,
                               long deadlineMillis) {
        Path repo = gitService.repoPath(project);
        if (!Files.exists(repo) || !Files.isDirectory(repo)) {
            throw ApiException.badRequest("项目本地路径不存在: " + repo);
        }
        GitResult inside = runner.run(repo, key, taskId, cancelCheck, deadlineMillis,
                "git", "rev-parse", "--is-inside-work-tree");
        if (!inside.ok() || !"true".equalsIgnoreCase(inside.output().trim())) {
            throw ApiException.badRequest("FILE_PATH 需要非 bare 工作仓库: " + repo);
        }
        return repo;
    }

    private Path prepareFilePath(Project project, String target, String key, Long taskId,
                                 BooleanSupplier cancelCheck, long deadlineMillis) {
        Path repo = checkFilePath(project, key, taskId, cancelCheck, deadlineMillis);
        String sha = revParse(repo, key, taskId, cancelCheck, deadlineMillis,
                "refs/heads/" + target + "^{commit}");
        if (sha.isBlank()) {
            throw ApiException.badRequest("目标分支不存在: " + target);
        }
        step(project, Map.of(), List.of(), repo, key, taskId, cancelCheck, deadlineMillis,
                "检出目标分支失败", "git", "checkout", "-f", "-B", target, sha);
        step(project, Map.of(), List.of(), repo, key, taskId, cancelCheck, deadlineMillis,
                "重置失败", "git", "reset", "--hard", sha);
        step(project, Map.of(), List.of(), repo, key, taskId, cancelCheck, deadlineMillis,
                "清理失败", "git", "clean", "-fd");
        return repo;
    }

    private String revParse(Path dir, String key, Long taskId, BooleanSupplier cancelCheck,
                            long deadlineMillis, String ref) {
        GitResult result = runner.run(dir, key, taskId, cancelCheck, deadlineMillis,
                "git", "rev-parse", "--verify", "--quiet", ref);
        return result.ok() ? result.output().strip().split("\n")[0] : "";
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
