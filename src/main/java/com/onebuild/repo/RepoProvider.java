package com.onebuild.repo;

import com.onebuild.git.BranchInfo;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import com.onebuild.task.MergeTask;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 仓库 Provider 抽象（Sprint 2.6）：覆盖 Git / SVN 的连通性校验、分支/路径列表、
 * 目标存在性与清理、合并/提交、工作空间（工作副本）准备与单步测试等共用能力。
 */
public interface RepoProvider {

    boolean supports(RepoType type);

    boolean isSvn();

    boolean isRemote(Project project);

    Path workspacePath(Project project);

    /** URL/凭证类型等语法与兼容校验（不访问网络）。 */
    void validateRules(String repoUrl, RepoType type, Long credentialId);

    /** 真实连通性校验；basePath 可为 null（例如凭证测试仅验证仓库根）。 */
    void validateConnection(String repoUrl, RepoType type, Long credentialId, String basePath);

    /** 凭证测试用连通性校验（不要求基准路径）。 */
    void testConnection(String repoUrl, RepoType type, Long credentialId);

    /** 来源候选列表（Git 分支 / SVN 来源路径；SVN 返回 BranchInfo.name=路径）。 */
    List<BranchInfo> listBranches(Project project);

    /** 指定基准路径/分支的最新元数据（SVN 用；Git 可为 null）。 */
    BranchInfo latestMeta(Project project, String path);

    /** 清理候选（Git refs / SVN 自动目标路径）；readOnly=true 时只读不 fetch。 */
    List<com.onebuild.git.GitService.BranchRef> listTargetRefs(Project project, boolean readOnly);

    boolean branchExists(Project project, String name);

    void deleteTarget(Project project, String target);

    String currentHeadBranch(Project project);

    RepoCheckResult checkOrPull(Project project, Long taskId, BooleanSupplier cancelCheck, long deadlineMillis);

    RepoMergeOutcome mergeLocal(MergeTask task, Project project, List<String> sources, String target,
                                BooleanSupplier cancelCheck, long deadlineMillis);

    Path prepareWorkspace(Project project, MergeTask task, String target, Long targetRevision, Long taskId,
                          BooleanSupplier cancelCheck, long deadlineMillis);

    /** 是否存在独立远端推送步骤（Git remote=true；SVN=false）。 */
    boolean separatePushStep(Project project);

    GitResult pushRemote(Long taskId, Project project, String target,
                         BooleanSupplier cancelCheck, long deadlineMillis);

    /** 计算目标分支/路径（调用方已完成来源规范化）。 */
    String computeTarget(Project project, List<String> sources);

    /** 解析路径当前修订号（SVN；Git 返回 null）。 */
    default Long resolveRevision(Project project, String path) {
        return null;
    }

    /** 路径浏览（SVN trunk/branches/tags 及子目录；Git 不支持返回空）。 */
    default List<com.onebuild.svn.SvnPathEntry> browsePaths(Project project, String path) {
        return List.of();
    }
}
