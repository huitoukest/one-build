package com.onebuild.repo;

import com.onebuild.common.ApiException;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.git.BranchInfo;
import com.onebuild.git.BranchNamingService;
import com.onebuild.git.GitResult;
import com.onebuild.git.GitService;
import com.onebuild.git.MergeOutcome;
import com.onebuild.git.MergeService;
import com.onebuild.git.WorkspaceService;
import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import com.onebuild.task.MergeTask;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Git Provider：包装既有 GitService/MergeService/WorkspaceService，保持 Git 全链路行为不变。 */
@Component
public class GitRepoProvider implements RepoProvider {

    private final GitService gitService;
    private final MergeService mergeService;
    private final WorkspaceService workspaceService;
    private final BranchNamingService branchNamingService;
    private final CredentialRepository credentialRepository;

    public GitRepoProvider(GitService gitService, MergeService mergeService,
                           WorkspaceService workspaceService, BranchNamingService branchNamingService,
                           CredentialRepository credentialRepository) {
        this.gitService = gitService;
        this.mergeService = mergeService;
        this.workspaceService = workspaceService;
        this.branchNamingService = branchNamingService;
        this.credentialRepository = credentialRepository;
    }

    @Override
    public boolean supports(RepoType type) {
        return type == RepoType.FILE_PATH || type == RepoType.GIT_HTTP || type == RepoType.GIT_SSH;
    }

    @Override
    public boolean isSvn() {
        return false;
    }

    @Override
    public boolean isRemote(Project project) {
        return gitService.isRemote(project);
    }

    @Override
    public Path workspacePath(Project project) {
        return gitService.workspacePath(project);
    }

    @Override
    public void validateRules(String repoUrl, RepoType type, Long credentialId) {
        if (type == RepoType.FILE_PATH) {
            return;
        }
        if (type == RepoType.GIT_HTTP) {
            if (!repoUrl.matches("(?i)https?://.+")) {
                throw ApiException.badRequest("Git HTTP 仓库地址必须为 http:// 或 https:// 开头");
            }
            if (repoUrl.matches("(?i)^[^\\s]+://[^/@\\s]+@")) {
                throw ApiException.badRequest("仓库地址禁止内嵌用户名/密码");
            }
            if (credentialId != null) {
                Credential credential = credentialRepository.findById(credentialId)
                        .orElseThrow(() -> ApiException.badRequest("凭证不存在"));
                String authType = credential.getAuthType();
                if (!"TOKEN".equals(authType) && !"USERNAME_PASSWORD".equals(authType)) {
                    throw ApiException.badRequest("GIT_HTTP 仅支持 TOKEN 或 USERNAME_PASSWORD 凭证");
                }
                if ("USERNAME_PASSWORD".equals(authType)
                        && (credential.getUsername() == null || credential.getUsername().isBlank())) {
                    throw ApiException.badRequest("USERNAME_PASSWORD 凭证的用户名不能为空");
                }
            }
            return;
        }
        boolean sshUrl = repoUrl.matches("(?i)ssh://.+")
                || repoUrl.matches("^[A-Za-z0-9._-]+@[A-Za-z0-9._:-]+:[^\\s]+$");
        if (!sshUrl) {
            throw ApiException.badRequest("GIT_SSH 仓库地址必须为 ssh:// 或 user@host:path 格式");
        }
        if (credentialId == null) {
            throw ApiException.badRequest("GIT_SSH 需要绑定 SSH_KEY 凭证");
        }
        Credential credential = credentialRepository.findById(credentialId)
                .orElseThrow(() -> ApiException.badRequest("凭证不存在"));
        if (!"SSH_KEY".equals(credential.getAuthType())) {
            throw ApiException.badRequest("GIT_SSH 需要绑定 SSH_KEY 凭证");
        }
    }

    @Override
    public void validateConnection(String repoUrl, RepoType type, Long credentialId, String basePath) {
        try {
            if (type == RepoType.FILE_PATH) {
                gitService.lsRemote(repoUrl);
            } else {
                gitService.lsRemote(repoUrl, type.name(), credentialId);
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("仓库连接失败: "
                    + com.onebuild.common.Masking.mask(String.valueOf(e.getMessage())));
        }
    }

    @Override
    public void testConnection(String repoUrl, RepoType type, Long credentialId) {
        validateConnection(repoUrl, type, credentialId, null);
    }

    @Override
    public List<BranchInfo> listBranches(Project project) {
        return gitService.listBranches(project);
    }

    @Override
    public BranchInfo latestMeta(Project project, String path) {
        return null;
    }

    @Override
    public List<GitService.BranchRef> listTargetRefs(Project project, boolean readOnly) {
        return readOnly ? gitService.listAllRefsReadOnly(project) : gitService.listAllRefs(project);
    }

    @Override
    public boolean branchExists(Project project, String name) {
        return gitService.branchExists(project, name);
    }

    @Override
    public void deleteTarget(Project project, String target) {
        if (gitService.isRemote(project)) {
            gitService.deleteRemoteBranch(project, target);
        } else {
            gitService.deleteLocalBranch(project, target);
        }
    }

    @Override
    public String currentHeadBranch(Project project) {
        return gitService.currentHeadBranch(project);
    }

    @Override
    public RepoCheckResult checkOrPull(Project project, Long taskId, BooleanSupplier cancelCheck,
                                       long deadlineMillis) {
        Path workspace = workspaceService.checkOrPull(project, taskId, cancelCheck, deadlineMillis);
        return new RepoCheckResult(workspace, "工作空间就绪: " + workspace);
    }

    @Override
    public RepoMergeOutcome mergeLocal(MergeTask task, Project project, List<String> sources, String target,
                                       BooleanSupplier cancelCheck, long deadlineMillis) {
        MergeOutcome out = mergeService.mergeLocal(task.getId(), project, sources, target,
                cancelCheck, deadlineMillis);
        return new RepoMergeOutcome(RepoMergeOutcome.Outcome.valueOf(out.outcome().name()),
                out.autoBranch(), out.conflictFiles(), out.conflictBranch(), out.baseCommitSha(),
                out.autoCommitSha(), null, null, out.log());
    }

    @Override
    public Path prepareWorkspace(Project project, MergeTask task, String target, Long targetRevision,
                                 Long taskId, BooleanSupplier cancelCheck, long deadlineMillis) {
        return workspaceService.prepare(project, target, taskId, cancelCheck, deadlineMillis);
    }

    @Override
    public boolean separatePushStep(Project project) {
        return gitService.isRemote(project);
    }

    @Override
    public GitResult pushRemote(Long taskId, Project project, String target,
                                BooleanSupplier cancelCheck, long deadlineMillis) {
        return mergeService.pushRemote(taskId, project, target, cancelCheck, deadlineMillis);
    }

    @Override
    public String computeTarget(Project project, List<String> sources) {
        return branchNamingService.compute(project, sources);
    }
}
