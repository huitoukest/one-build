package com.onebuild.repo;

import com.onebuild.git.BranchInfo;
import com.onebuild.git.BranchNamingService;
import com.onebuild.git.GitResult;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnService;
import com.onebuild.task.MergeTask;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/** SVN Provider：委托 SvnService；autoPush/独立推送步骤不适用。 */
@Component
public class SvnRepoProvider implements RepoProvider {

    private final SvnService svnService;
    private final GitService gitService;
    private final BranchNamingService branchNamingService;

    public SvnRepoProvider(SvnService svnService, GitService gitService,
                           BranchNamingService branchNamingService) {
        this.svnService = svnService;
        this.gitService = gitService;
        this.branchNamingService = branchNamingService;
    }

    @Override
    public boolean supports(RepoType type) {
        return type == RepoType.SVN;
    }

    @Override
    public boolean isSvn() {
        return true;
    }

    @Override
    public boolean isRemote(Project project) {
        return true;
    }

    @Override
    public Path workspacePath(Project project) {
        return gitService.workspacePath(project);
    }

    @Override
    public void validateRules(String repoUrl, RepoType type, Long credentialId) {
        svnService.validateRules(repoUrl, credentialId);
    }

    @Override
    public void validateConnection(String repoUrl, RepoType type, Long credentialId, String basePath) {
        svnService.validateConnection(repoUrl, credentialId, basePath);
    }

    @Override
    public void testConnection(String repoUrl, RepoType type, Long credentialId) {
        svnService.testConnection(repoUrl, credentialId);
    }

    @Override
    public List<BranchInfo> listBranches(Project project) {
        return svnService.listSourcePaths(project);
    }

    @Override
    public BranchInfo latestMeta(Project project, String path) {
        return svnService.latestMeta(project, path);
    }

    @Override
    public List<GitService.BranchRef> listTargetRefs(Project project, boolean readOnly) {
        return svnService.listAutoTargets(project, readOnly);
    }

    @Override
    public boolean branchExists(Project project, String name) {
        return svnService.pathExists(project, name);
    }

    @Override
    public void deleteTarget(Project project, String target) {
        svnService.deleteTargetPath(project, target);
    }

    @Override
    public String currentHeadBranch(Project project) {
        return null;
    }

    @Override
    public RepoCheckResult checkOrPull(Project project, Long taskId, BooleanSupplier cancelCheck,
                                       long deadlineMillis) {
        String summary = svnService.checkSummary(project, taskId, cancelCheck, deadlineMillis);
        return new RepoCheckResult(null, summary);
    }

    @Override
    public RepoMergeOutcome mergeLocal(MergeTask task, Project project, List<String> sources, String target,
                                       BooleanSupplier cancelCheck, long deadlineMillis) {
        return svnService.mergeAndCommit(task, project, sources, target, cancelCheck, deadlineMillis);
    }

    @Override
    public Path prepareWorkspace(Project project, MergeTask task, String target, Long targetRevision,
                                 Long taskId, BooleanSupplier cancelCheck, long deadlineMillis) {
        return svnService.prepareWorkspace(project, task, target, targetRevision, taskId,
                cancelCheck, deadlineMillis);
    }

    @Override
    public boolean separatePushStep(Project project) {
        return false;
    }

    @Override
    public GitResult pushRemote(Long taskId, Project project, String target,
                                BooleanSupplier cancelCheck, long deadlineMillis) {
        return new GitResult(1, "SVN 无独立远端推送步骤，已随合并提交");
    }

    @Override
    public String computeTarget(Project project, List<String> sources) {
        return branchNamingService.compute(project, sources);
    }

    @Override
    public Long resolveRevision(Project project, String path) {
        return svnService.resolvePathRevision(project, path);
    }

    @Override
    public List<com.onebuild.svn.SvnPathEntry> browsePaths(Project project, String path) {
        return svnService.listEntries(project, path);
    }
}
