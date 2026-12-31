package com.onebuild.project;

import com.onebuild.audit.AuditService;
import com.onebuild.cleanup.BranchCleanupPolicyRepository;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PageResult;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentAccess;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.BranchCacheService;
import com.onebuild.git.BranchInfo;
import com.onebuild.git.GitService;
import com.onebuild.repo.RepoProvider;
import com.onebuild.repo.RepoProviderRegistry;
import com.onebuild.svn.SvnPaths;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskEnums;
import com.onebuild.trigger.StepCatalogService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 项目服务。
 *
 * 来源信息已并入项目；删除项目进入回收站，支持恢复与到期清理。
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);
    private static final Long ACTIVE_BATCH = 0L;
    private static final String STATUS_SUCCESS = "SUCCESS";
    private static final String STATUS_MERGED = "MERGED";

    private final ProjectRepository repository;
    private final CredentialRepository credentialRepository;
    private final EnvironmentRepository environmentRepository;
    private final GitService gitService;
    private final RepoProviderRegistry repoProviders;
    private final ProjectLockRepository lockRepository;
    private final AutoBranchRepository autoBranchRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository stepRepository;
    private final StepCatalogService stepCatalogService;
    private final MergeTaskRepository taskRepository;
    private final ProjectDeploymentService deploymentService;
    private final BranchCacheService branchCacheService;
    private final BranchCleanupPolicyRepository cleanupPolicyRepository;
    private final AuditService auditService;
    private final OwnerService ownerService;
    private final AppProperties props;

    public ProjectService(ProjectRepository repository, CredentialRepository credentialRepository,
                          EnvironmentRepository environmentRepository, GitService gitService,
                          RepoProviderRegistry repoProviders,
                          ProjectLockRepository lockRepository, AutoBranchRepository autoBranchRepository,
                          TriggerConfigRepository configRepository, TriggerStepRepository stepRepository,
                          StepCatalogService stepCatalogService,
                          MergeTaskRepository taskRepository, ProjectDeploymentService deploymentService,
                          BranchCacheService branchCacheService,
                          BranchCleanupPolicyRepository cleanupPolicyRepository,
                          AuditService auditService, OwnerService ownerService,
                          AppProperties props) {
        this.repository = repository;
        this.credentialRepository = credentialRepository;
        this.environmentRepository = environmentRepository;
        this.gitService = gitService;
        this.repoProviders = repoProviders;
        this.lockRepository = lockRepository;
        this.autoBranchRepository = autoBranchRepository;
        this.configRepository = configRepository;
        this.stepRepository = stepRepository;
        this.stepCatalogService = stepCatalogService;
        this.taskRepository = taskRepository;
        this.deploymentService = deploymentService;
        this.branchCacheService = branchCacheService;
        this.cleanupPolicyRepository = cleanupPolicyRepository;
        this.auditService = auditService;
        this.ownerService = ownerService;
        this.props = props;
    }

    /**
     * 项目分页列表。
     *
     * 包含禁用项目，排除回收站项目。
     *
     * @param keyword 名称关键字
     * @param page 页码
     * @param size 每页大小
     * @return 分页结果
     */
    public PageResult<Map<String, Object>> list(String keyword, int page, int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, size),
                Sort.by(Sort.Direction.DESC, "updatedAt"));
        boolean ordinaryAdmin = CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin();
        Page<Project> result;
        if (ordinaryAdmin) {
            Long ownerId = ownerService.currentUserId();
            if (ownerId == null) {
                return new PageResult<>(0L, page, size, List.of());
            }
            result = (keyword == null || keyword.isBlank())
                    ? repository.findByDeletedAtIsNullAndOwnerId(ownerId, pageable)
                    : repository.findByDeletedAtIsNullAndOwnerIdAndNameContainingIgnoreCase(
                            ownerId, keyword.trim(), pageable);
        } else {
            result = (keyword == null || keyword.isBlank())
                    ? repository.findByDeletedAtIsNull(pageable)
                    : repository.findByDeletedAtIsNullAndNameContainingIgnoreCase(keyword.trim(), pageable);
        }
        List<Map<String, Object>> items = result.getContent().stream().map(this::view).toList();
        return new PageResult<>(result.getTotalElements(), page, size, items);
    }

    /**
     * 新增项目。
     *
     * @param name 名称
     * @param repoUrl 仓库地址
     * @param repoType 地址类型
     * @param credentialId 凭证
     * @param baseBranch 基准分支
     * @return 项目视图
     */
    public Map<String, Object> create(String name, String repoUrl, String repoType,
                                      Long credentialId, String baseBranch, Boolean autoPush) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("项目名称不能为空");
        }
        if (repoUrl == null || repoUrl.isBlank()) {
            throw ApiException.badRequest("仓库地址不能为空");
        }
        if (repository.existsByName(name)) {
            throw ApiException.conflict("NAME_EXISTS", "项目名称已存在", null);
        }
        if (repository.existsByRepoUrl(repoUrl)) {
            throw ApiException.conflict("REPO_EXISTS", "仓库地址已存在", null);
        }
        RepoType type = parseType(repoType);
        validateCredential(credentialId);
        RepoProvider provider = repoProviders.forType(type);
        provider.validateRules(repoUrl, type, credentialId);
        String effectiveBase = normalizeBaseBranch(type, baseBranch);
        provider.validateConnection(repoUrl, type, credentialId, type == RepoType.SVN ? effectiveBase : null);
        Project project = new Project();
        project.setName(name);
        project.setRepoUrl(repoUrl);
        project.setRepoType(type.name());
        project.setCredentialId(credentialId);
        project.setBaseBranch(effectiveBase);
        project.setAutoPush(type == RepoType.SVN || autoPush == null || autoPush); // 缺省/null => true；SVN 始终开启语义
        project.setEnabled(true);
        project.setDeleteBatchId(ACTIVE_BATCH);
        project.setOwnerId(ownerService.currentOwnerId());
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = repository.save(project);
        refreshMetaQuietly(project);
        auditService.record("CREATE", "PROJECT", String.valueOf(project.getId()),
                "新建项目 " + project.getName() + "（" + type.name() + "）");
        return view(project);
    }

    /**
     * 校验仓库连接（兼容旧签名，等价 FILE_PATH）。
     *
     * @param repoUrl 仓库地址
     * @return 校验结果
     */
    public Map<String, Object> validateRepo(String repoUrl) {
        return validateRepo(repoUrl, "FILE_PATH", null);
    }

    /**
     * 校验仓库连接：远程类型按类型与凭证做真实 ls-remote。
     *
     * @param repoUrl 仓库地址
     * @param repoType 地址类型，可空（默认 FILE_PATH）
     * @param credentialId 凭证 ID，可空
     * @return 校验结果
     */
    public Map<String, Object> validateRepo(String repoUrl, String repoType, Long credentialId) {
        if (repoUrl == null || repoUrl.isBlank()) {
            throw ApiException.badRequest("仓库地址不能为空");
        }
        validateCredential(credentialId);
        RepoType type = parseType(repoType);
        RepoProvider provider = repoProviders.forType(type);
        provider.validateRules(repoUrl, type, credentialId);
        if (type == RepoType.SVN) {
            provider.validateConnection(repoUrl, type, credentialId, null);
        } else {
            provider.validateConnection(repoUrl, type, credentialId, null);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("message", "仓库连接成功");
        return result;
    }

    /**
     * 修改项目。
     *
     * @param id 项目 ID
     * @param name 名称
     * @param repoUrl 仓库地址
     * @param repoType 地址类型
     * @param credentialId 凭证
     * @param baseBranch 基准分支
     * @return 项目视图
     */
    public Map<String, Object> update(Long id, String name, String repoUrl, String repoType,
                                      Long credentialId, String baseBranch, Boolean autoPush) {
        Project project = getActive(id);
        if (name == null || name.isBlank() || repoUrl == null || repoUrl.isBlank()) {
            throw ApiException.badRequest("项目名称与仓库地址不能为空");
        }
        RepoType type = parseType(repoType);
        String newBase = normalizeBaseBranch(type, baseBranch);
        boolean changedUrl = !project.getRepoUrl().equals(repoUrl);
        boolean changedType = !type.name().equals(project.getRepoType());
        boolean changedRepo = changedUrl || changedType;
        boolean changedBase = !project.getBaseBranch().equals(newBase);
        boolean changedCredential = !java.util.Objects.equals(project.getCredentialId(), credentialId);
        boolean changedAutoPush = autoPush != null
                && !Boolean.valueOf(project.getAutoPush() == null || project.getAutoPush()).equals(autoPush);
        boolean changedTarget = changedRepo || changedBase || changedCredential || changedAutoPush;
        if (changedTarget && isBusy(id)) {
            throw ApiException.conflict("PROJECT_BUSY",
                    "项目忙碌，禁止修改仓库/基准分支/凭证/自动推送开关", null);
        }
        if (!project.getName().equals(name) && repository.existsByName(name)) {
            throw ApiException.conflict("NAME_EXISTS", "项目名称已存在", null);
        }
        if (changedUrl && repository.existsByRepoUrl(repoUrl)) {
            throw ApiException.conflict("REPO_EXISTS", "仓库地址已存在", null);
        }
        if (changedCredential) {
            validateCredential(credentialId);
        }
        if (changedRepo || (type != RepoType.FILE_PATH && changedCredential)
                || (type == RepoType.SVN && changedBase)) {
            RepoProvider provider = repoProviders.forType(type);
            provider.validateRules(repoUrl, type, credentialId);
            provider.validateConnection(repoUrl, type, credentialId, type == RepoType.SVN ? newBase : null);
        }
        Project before = copyOf(project);
        project.setName(name);
        project.setRepoUrl(repoUrl);
        project.setRepoType(type.name());
        project.setCredentialId(credentialId);
        project.setBaseBranch(newBase);
        if (type == RepoType.SVN) {
            project.setAutoPush(true); // SVN 不适用 autoPush：始终提交目标路径
        } else if (autoPush != null) {
            project.setAutoPush(autoPush);
        } else if (project.getAutoPush() == null) {
            project.setAutoPush(true);
        }
        project.setUpdatedAt(LocalDateTime.now());
        project = repository.save(project);
        branchCacheService.invalidate(id);
        boolean busy = isBusy(id);
        if (changedUrl || changedType) {
            cleanupOldPaths(project, before);
        } else if (!busy && !before.getName().equals(name) && type != RepoType.FILE_PATH) {
            moveWorkspaceQuietly(before, project);
        }
        refreshMetaQuietly(project);
        auditService.record("UPDATE", "PROJECT", String.valueOf(id),
                "修改项目 " + project.getName() + "：仓库/基准/凭证/推送设置");
        return view(project);
    }

    /**
     * 启用或禁用项目。
     *
     * 禁用时级联禁用由项目导致的配置；启用时只恢复此前被项目禁用项，不覆盖手工禁用。
     *
     * @param id 项目 ID
     * @param enabled 是否启用
     * @return 项目视图
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> toggle(Long id, boolean enabled) {
        Project project = getActive(id);
        project.setEnabled(enabled);
        project.setUpdatedAt(LocalDateTime.now());
        repository.save(project);
        cascadeConfigEnabled(id, enabled);
        branchCacheService.invalidate(id);
        auditService.record("UPDATE", "PROJECT", String.valueOf(id),
                (enabled ? "启用项目 " : "禁用项目 ") + project.getName());
        return view(project);
    }

    /**
     * 删除项目到回收站。
     *
     * @param id 项目 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        Project project = getActive(id);
        if (isBusy(id)) {
            throw ApiException.conflict("PROJECT_BUSY", "项目忙碌，禁止删除", null);
        }
        long batch = System.currentTimeMillis();
        project.setEnabled(false);
        project.setDeletedAt(LocalDateTime.now());
        project.setDeleteBatchId(batch);
        project.setUpdatedAt(LocalDateTime.now());
        repository.save(project);
        softDeleteConfigs(id, batch);
        branchCacheService.invalidate(id);
        auditService.record("DELETE", "PROJECT", String.valueOf(id),
                "项目 " + project.getName() + " 移入回收站");
        log.info("项目进入回收站 id={}, name={}, batch={}", id, project.getName(), batch);
    }

    /**
     * 从回收站恢复项目。
     *
     * @param id 项目 ID
     * @return 项目视图
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> restore(Long id) {
        Project project = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        requireAdminProjectAccessFromRepository(project);
        if (project.getDeletedAt() == null) {
            throw ApiException.badRequest("项目不在回收站");
        }
        long batch = project.getDeleteBatchId() == null ? 0L : project.getDeleteBatchId();
        restoreConfigs(project, batch);
        project.setDeletedAt(null);
        project.setDeleteBatchId(ACTIVE_BATCH);
        project.setEnabled(true);
        project.setUpdatedAt(LocalDateTime.now());
        repository.save(project);
        branchCacheService.invalidate(id);
        auditService.record("UPDATE", "PROJECT", String.valueOf(id),
                "从回收站恢复项目 " + project.getName());
        log.info("回收站恢复项目 id={}, name={}", id, project.getName());
        return view(project);
    }

    /**
     * 彻底删除回收站项目。
     *
     * 仅清理项目、配置、步骤与本地缓存；历史任务与日志保留用于审计。
     *
     * @param id 项目 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void purge(Long id) {
        Project project = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        requireAdminProjectAccessFromRepository(project);
        if (project.getDeletedAt() == null) {
            throw ApiException.badRequest("项目未删除，禁止彻底清理");
        }
        purgeConfigs(id);
        cleanupPolicyRepository.findByProjectId(id).ifPresent(cleanupPolicyRepository::delete);
        autoBranchRepository.deleteAll(autoBranchRepository.findByProjectId(id));
        repository.delete(project);
        cleanupProjectPaths(project, true);
        branchCacheService.invalidate(id);
        auditService.record("DELETE", "PROJECT", String.valueOf(id),
                "彻底清理回收站项目 " + project.getName());
        log.info("彻底清理项目 id={}, name={}", id, project.getName());
    }

    /**
     * 回收站列表。
     *
     * @return 回收站项目
     */
    public List<Map<String, Object>> recycle() {
        List<Project> projects;
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            Long ownerId = ownerService.currentUserId();
            if (ownerId == null) {
                return List.of();
            }
            projects = repository.findByDeletedAtIsNotNullAndOwnerIdOrderByDeletedAtDesc(ownerId);
        } else {
            projects = repository.findByDeletedAtIsNotNullOrderByDeletedAtDesc();
        }
        return projects.stream().map(this::view).toList();
    }

    /**
     * 清理过期回收站项目。
     *
     * @param retentionDays 保留天数
     * @return 清理数量
     */
    @Transactional(rollbackFor = Exception.class)
    public int purgeExpired(int retentionDays) {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(Math.max(0, retentionDays));
        List<Project> expired = repository.findByDeletedAtBefore(cutoff);
        int count = 0;
        for (Project project : expired) {
            try {
                purge(project.getId());
                count++;
            } catch (Exception e) {
                log.warn("清理回收站项目失败 id={}", project.getId(), e);
            }
        }
        return count;
    }

    /**
     * 分支分页。
     *
     * @param id 项目 ID
     * @param page 页码
     * @param size 每页大小
     * @return 分支分页
     */
    public PageResult<BranchInfo> branches(Long id, int page, int size) {
        Project project = getActive(id);
        List<BranchInfo> all = branchCacheService.list(project);
        return paginateBranches(all, project, page, size);
    }

    /** 强制刷新（远程 fetch --prune）并更新分支缓存；失败保留旧缓存并抛错。 */
    public PageResult<BranchInfo> refreshBranches(Long id, int page, int size) {
        Project project = getActive(id);
        List<BranchInfo> all = branchCacheService.refresh(project);
        return paginateBranches(all, project, page, size);
    }

    private PageResult<BranchInfo> paginateBranches(List<BranchInfo> all, Project project,
                                                    int page, int size) {
        String base = project.getBaseBranch();
        List<BranchInfo> filtered = all.stream()
                .filter(b -> !b.name().equals(base))
                .toList();
        int from = Math.min(Math.max(0, page) * Math.max(1, size), filtered.size());
        int to = Math.min(from + Math.max(1, size), filtered.size());
        return new PageResult<>(filtered.size(), page, size, new ArrayList<>(filtered.subList(from, to)));
    }

    /**
     * SVN 路径浏览（trunk/branches/tags 及子目录；分页/排序；仅 SVN 项目）。
     */
    public PageResult<Map<String, Object>> svnPaths(Long id, String path, int page, int size,
                                                    String sort, String order) {
        Project project = getActive(id);
        if (RepoType.of(project.getRepoType()) != RepoType.SVN) {
            throw ApiException.badRequest("仅 SVN 项目支持路径浏览");
        }
        String sortField = sort == null || sort.isBlank() ? "time" : sort.trim().toLowerCase();
        if (!List.of("time", "name").contains(sortField)) {
            throw ApiException.badRequest("排序字段仅支持 time / name");
        }
        String orderDir = order == null || order.isBlank()
                ? ("name".equals(sortField) ? "asc" : "desc") : order.trim().toLowerCase();
        if (!List.of("asc", "desc").contains(orderDir)) {
            throw ApiException.badRequest("排序方向仅支持 asc / desc");
        }
        List<com.onebuild.svn.SvnPathEntry> all = new ArrayList<>(
                repoProviders.forProject(project).browsePaths(project, path));
        java.util.Comparator<com.onebuild.svn.SvnPathEntry> comparator;
        if ("name".equals(sortField)) {
            comparator = java.util.Comparator.comparing(com.onebuild.svn.SvnPathEntry::name,
                    String.CASE_INSENSITIVE_ORDER);
        } else {
            comparator = java.util.Comparator.comparingLong(com.onebuild.svn.SvnPathEntry::epochSeconds);
        }
        if ("desc".equals(orderDir)) {
            comparator = comparator.reversed();
        }
        all.sort(comparator);
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, 200);
        int from = Math.min(all.size(), safePage * safeSize);
        int to = Math.min(all.size(), from + safeSize);
        List<Map<String, Object>> items = new ArrayList<>();
        for (com.onebuild.svn.SvnPathEntry e : all.subList(from, to)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", e.path());
            item.put("name", e.name());
            item.put("kind", e.kind());
            item.put("revision", e.revision());
            item.put("author", e.author());
            item.put("epochSeconds", e.epochSeconds());
            item.put("commitTime", e.commitTime());
            items.add(item);
        }
        return new PageResult<>(all.size(), safePage, safeSize, items);
    }

    /**
     * 最近目标分支。
     *
     * @param id 项目 ID
     * @return 目标分支信息
     */
    public Map<String, Object> actualBranch(Long id) {
        getActive(id);
        List<AutoBranch> branches =
                autoBranchRepository.findByProjectIdAndDeletedFalseOrderByLastUsedAtDesc(id);
        Map<String, Object> result = new LinkedHashMap<>();
        if (branches.isEmpty()) {
            result.put("autoBranch", null);
            result.put("sourceBranches", List.of());
            return result;
        }
        AutoBranch branch = branches.get(0);
        result.put("autoBranch", branch.getBranchName());
        result.put("baseBranch", branch.getBaseBranch());
        result.put("sourceBranches", branch.getSourceBranches() == null ? List.of()
                : List.of(branch.getSourceBranches().split(",")));
        return result;
    }

    /**
     * 项目锁状态。
     *
     * @param id 项目 ID
     * @return 锁信息
     */
    public Map<String, Object> availability(Long id) {
        getActive(id);
        Map<String, Object> result = new LinkedHashMap<>();
        ProjectLock lock = lockRepository.findById(id).orElse(null);
        List<MergeTask> activeAll = taskRepository.findByProjectIdAndStatusInOrderByIdAsc(
                id, TaskEnums.ACTIVE_STATUSES);
        List<MergeTask> active = activeAll.stream()
                .filter(t -> canAccessTaskEnvironment(t.getEnvironmentId())).toList();
        List<MergeTask> queued = active.stream()
                .filter(t -> TaskEnums.TaskStatus.QUEUED.name().equals(t.getStatus())).toList();
        MergeTask running = active.stream()
                .filter(t -> TaskEnums.RUNNING_STATUSES.contains(t.getStatus()))
                .findFirst().orElse(null);
        MergeTask occupying = running != null ? running
                : (queued.isEmpty() ? null : queued.get(0));
        result.put("busy", lock != null || !activeAll.isEmpty());
        if (occupying != null) {
            result.put("taskId", occupying.getId());
            result.put("operator", occupying.getCreatedByName() == null
                    ? "system" : occupying.getCreatedByName());
            result.put("startedAt", occupying.getStartedAt() == null
                    ? occupying.getCreatedAt() : occupying.getStartedAt());
        } else if (lock != null) {
            Long lockedTaskId = lock.getTaskId();
            MergeTask lockedTask = lockedTaskId == null ? null
                    : taskRepository.findById(lockedTaskId).orElse(null);
            // 锁关联任务对当前用户不可见时，仅保留 busy=true，不输出任何占用任务明细
            if (lockedTask == null || canAccessTaskEnvironment(lockedTask.getEnvironmentId())) {
                result.put("taskId", lockedTaskId);
                result.put("operator", lockedTaskId == null ? "system"
                        : taskRepository.findById(lockedTaskId)
                                .map(MergeTask::getCreatedByName).orElse("system"));
                result.put("startedAt", lock.getAcquiredAt());
            }
        }
        result.put("queuedCount", queued.size());
        List<Map<String, Object>> queueItems = new ArrayList<>();
        for (int i = 0; i < queued.size(); i++) {
            MergeTask t = queued.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("taskId", t.getId());
            item.put("environmentId", t.getEnvironmentId());
            item.put("environmentName", t.getEnvironmentId() == null ? null
                    : environmentRepository.findById(t.getEnvironmentId())
                            .map(Environment::getName).orElse(null));
            item.put("createdByName", t.getCreatedByName());
            item.put("createdAt", t.getCreatedAt());
            item.put("status", t.getStatus());
            item.put("queuePosition", i + 1);
            queueItems.add(item);
        }
        result.put("queued", queueItems);
        return result;
    }

    private boolean isBusy(Long projectId) {
        return lockRepository.findById(projectId).isPresent()
                || taskRepository.existsByProjectIdAndStatusIn(projectId, TaskEnums.ACTIVE_STATUSES);
    }

    /**
     * 本项目已配置步骤的环境（平铺展示）。
     *
     * @param id 项目 ID
     * @return 环境列表
     */
    public List<Map<String, Object>> deployEnvironments(Long id) {
        Project project = getActive(id);
        List<TriggerConfig> configs =
                configRepository.findByProjectIdAndDeleteBatchIdOrderByIdAsc(id, ACTIVE_BATCH);
        List<Map<String, Object>> result = new ArrayList<>();
        for (TriggerConfig config : configs) {
            Environment environment = environmentRepository
                    .findByIdAndDeletedAtIsNull(config.getEnvironmentId())
                    .orElse(null);
            if (environment == null || !EnvironmentAccess.canAccess(environment, ownerService)) {
                continue;
            }
            stepCatalogService.ensureBuiltins(config.getId());
            long stepCount = stepCatalogService.resolvePlan(config, project, true).size();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("environmentId", environment.getId());
            item.put("name", environment.getName());
            item.put("envKey", environment.getEnvKey());
            item.put("description", environment.getDescription());
            item.put("environmentEnabled", Boolean.TRUE.equals(environment.getEnabled()));
            item.put("adminOnly", Boolean.TRUE.equals(environment.getAdminOnly()));
            item.put("configId", config.getId());
            item.put("configEnabled", Boolean.TRUE.equals(config.getEnabled()));
            item.put("stepCount", stepCount);
            item.put("selectable", stepCount > 0
                    && Boolean.TRUE.equals(project.getEnabled())
                    && Boolean.TRUE.equals(environment.getEnabled())
                    && Boolean.TRUE.equals(config.getEnabled()));
            result.add(item);
        }
        return result;
    }

    /**
     * 最后选入人与最近构建成功的人。
     *
     * @param id 项目 ID
     * @return 操作人信息
     */
    public Map<String, Object> operators(Long id) {
        getActive(id);
        return operatorsInternal(id, deploymentService.resolvedEnvironmentId(id));
    }

    /**
     * 按环境查询操作人，lastSelector 优先取该环境选入人。
     *
     * @param id 项目 ID
     * @param environmentId 环境 ID（可选）
     * @return 操作人信息
     */
    public Map<String, Object> operators(Long id, Long environmentId) {
        getActive(id);
        if (environmentId != null) {
            Environment environment = environmentRepository.findById(environmentId).orElse(null);
            if (environment != null && !EnvironmentAccess.canAccess(environment, ownerService)) {
                throw ApiException.forbidden("仅管理员可访问该环境");
            }
        }
        return operatorsInternal(id, environmentId);
    }

    private Map<String, Object> operatorsInternal(Long id, Long environmentId) {
        Map<String, Object> result = new LinkedHashMap<>();
        String selector = deploymentService.selectionUpdatedBy(id, environmentId);
        if (selector == null || selector.isBlank()) {
            selector = taskRepository.findByProjectIdOrderByIdDesc(id).stream()
                    .filter(t -> t.getCreatedByName() != null && !t.getCreatedByName().isBlank())
                    .filter(t -> canAccessTaskEnvironment(t.getEnvironmentId()))
                    .sorted(java.util.Comparator.comparing(MergeTask::getCreatedAt,
                            java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())).reversed())
                    .map(MergeTask::getCreatedByName)
                    .findFirst().orElse(null);
        }
        result.put("lastSelector", selector);
        Set<String> people = new LinkedHashSet<>();
        for (MergeTask task : taskRepository
                .findTop20ByProjectIdAndStatusOrderByFinishedAtDesc(id, STATUS_SUCCESS)) {
            if (!canAccessTaskEnvironment(task.getEnvironmentId())) {
                continue;
            }
            if (task.getCreatedByName() != null && !task.getCreatedByName().isBlank()) {
                people.add(task.getCreatedByName());
            }
            if (people.size() >= 3) {
                break;
            }
        }
        result.put("recentSuccessPeople", new ArrayList<>(people));
        return result;
    }

    private boolean canAccessTaskEnvironment(Long environmentId) {
        if (environmentId == null) {
            return true;
        }
        return EnvironmentAccess.canAccess(
                environmentRepository.findById(environmentId).orElse(null), ownerService);
    }

    /**
     * 最近一次成功任务的来源分支。
     *
     * @param id 项目 ID
     * @return 来源分支
     */
    public Map<String, Object> lastSelection(Long id) {
        getActive(id);
        List<String> sources = taskRepository
                .findByProjectIdAndStatusInOrderByFinishedAtDesc(
                        id, List.of(STATUS_SUCCESS, STATUS_MERGED)).stream()
                .filter(t -> canAccessTaskEnvironment(t.getEnvironmentId()))
                .findFirst()
                .map(MergeTask::getSourceBranches)
                .map(text -> List.of(text.split(",")))
                .orElse(List.of());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sourceBranches", sources);
        return result;
    }

    /**
     * 获取未删除项目。
     *
     * @param id 项目 ID
     * @return 项目
     */
    public Project getActive(Long id) {
        Project project = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        requireAdminProjectAccess(project);
        return project;
    }

    /** 普通管理员仅可访问归属本人的项目；超管/系统/普通用户不受此限（普通用户保持既有读取/部署权限）。 */
    private void requireAdminProjectAccess(Project project) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该项目");
        }
    }

    private void requireAdminProjectAccessFromRepository(Project project) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限操作该项目");
        }
    }

    /**
     * 兼容旧调用，等价于 getActive。
     *
     * @param id 项目 ID
     * @return 项目
     */
    public Project get(Long id) {
        return getActive(id);
    }

    /**
     * 项目详情视图，复用列表 view；不存在返回 NOT_FOUND。
     *
     * @param id 项目 ID
     * @return 项目视图
     */
    public Map<String, Object> detail(Long id) {
        return view(getActive(id));
    }

    private void validateCredential(Long credentialId) {
        if (credentialId == null) {
            return;
        }
        Credential credential = credentialRepository.findById(credentialId)
                .orElseThrow(() -> ApiException.badRequest("凭证不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(credential.getOwnerId())) {
            throw ApiException.forbidden("普通管理员仅可引用归属本人的凭证");
        }
    }

    private RepoType parseType(String repoType) {
        try {
            return RepoType.of(repoType);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private String normalizeBaseBranch(RepoType type, String raw) {
        if (type == RepoType.SVN) {
            String value = raw == null || raw.isBlank() ? "/trunk" : raw;
            return SvnPaths.normalize(value);
        }
        return raw == null || raw.isBlank() ? "master" : raw;
    }

    /**
     * 远程 URL 语法与凭证类型兼容校验（FILE_PATH 保持现状，不校验凭证类型）。
     */
    private void validateRemoteRules(String repoUrl, RepoType type, Long credentialId) {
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

    /**
     * 真实连通性校验：失败抛 400，调用方在写库前调用，失败不落库。
     */
    private void validateRepoConnection(String repoUrl, RepoType type, Long credentialId) {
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

    private void cascadeConfigEnabled(Long projectId, boolean enabled) {
        List<TriggerConfig> configs =
                configRepository.findByProjectIdAndDeleteBatchIdOrderByIdAsc(projectId, ACTIVE_BATCH);
        for (TriggerConfig config : configs) {
            if (enabled) {
                if (Boolean.TRUE.equals(config.getDisabledByProject())) {
                    config.setEnabled(true);
                    config.setDisabledByProject(false);
                    config.setUpdatedAt(LocalDateTime.now());
                    configRepository.save(config);
                }
            } else if (Boolean.TRUE.equals(config.getEnabled())) {
                config.setEnabled(false);
                config.setDisabledByProject(true);
                config.setUpdatedAt(LocalDateTime.now());
                configRepository.save(config);
            }
        }
    }

    private void softDeleteConfigs(Long projectId, long batch) {
        LocalDateTime now = LocalDateTime.now();
        for (TriggerConfig config : configRepository
                .findByProjectIdAndDeleteBatchIdOrderByIdAsc(projectId, ACTIVE_BATCH)) {
            config.setDeleteBatchId(batch);
            config.setDeletedAt(now);
            config.setUpdatedAt(now);
            configRepository.save(config);
            for (TriggerStep step : stepRepository
                    .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(config.getId(), ACTIVE_BATCH)) {
                step.setDeleteBatchId(batch);
                step.setDeletedAt(now);
                step.setUpdatedAt(now);
                stepRepository.save(step);
            }
        }
    }

    private void restoreConfigs(Project project, long batch) {
        List<TriggerConfig> configs =
                configRepository.findByProjectIdAndDeleteBatchIdOrderByIdAsc(project.getId(), batch);
        for (TriggerConfig config : configs) {
            boolean exists = configRepository
                    .findByProjectIdAndEnvironmentIdAndDeleteBatchId(
                            project.getId(), config.getEnvironmentId(), ACTIVE_BATCH)
                    .isPresent();
            if (exists) {
                throw ApiException.conflict("RESTORE_CONFLICT",
                        "恢复失败：环境 " + config.getEnvironmentId() + " 已存在活跃配置", null);
            }
        }
        for (TriggerConfig config : configs) {
            config.setDeleteBatchId(ACTIVE_BATCH);
            config.setDeletedAt(null);
            if (Boolean.TRUE.equals(config.getDisabledByProject())) {
                config.setEnabled(true);
                config.setDisabledByProject(false);
            }
            config.setUpdatedAt(LocalDateTime.now());
            configRepository.save(config);
            for (TriggerStep step : stepRepository
                    .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(config.getId(), batch)) {
                step.setDeleteBatchId(ACTIVE_BATCH);
                step.setDeletedAt(null);
                step.setUpdatedAt(LocalDateTime.now());
                stepRepository.save(step);
            }
        }
    }

    private void purgeConfigs(Long projectId) {
        for (TriggerConfig config : configRepository.findByProjectId(projectId)) {
            stepRepository.deleteAll(
                    stepRepository.findByTriggerConfigIdOrderByStepIndexAsc(config.getId()));
            configRepository.delete(config);
        }
    }

    /** 项目磁盘清理：FILE_PATH 绝不删源路径；远程清 workspace/bare/{id}_* 与 init 目录；SVN 无 bare。 */
    private void cleanupProjectPaths(Project project, boolean includeIdStar) {
        Path source = gitService.isRemote(project) ? null : gitService.repoPath(project);
        if (RepoType.of(project.getRepoType()) != RepoType.SVN) {
            Path bare = gitService.barePath(project.getId());
            if (!samePath(bare, source)) {
                gitService.deleteRecursively(bare);
            }
        }
        if (gitService.isRemote(project)) {
            Path workspace = gitService.workspacePath(project);
            if (!samePath(workspace, source)) {
                gitService.deleteRecursively(workspace);
            }
            if (includeIdStar) {
                cleanupIdStarDirs(project.getId(), source);
            }
        }
        gitService.deleteRecursively(initRoot().resolve(String.valueOf(project.getId())));
    }

    /** URL/类型变更：清旧 bare/旧远程目录（按旧项目计算），防护不删新/旧 FILE_PATH 源路径；SVN 无 bare。 */
    private void cleanupOldPaths(Project current, Project before) {
        Path currentSource = gitService.isRemote(current) ? null : gitService.repoPath(current);
        Path oldSource = gitService.isRemote(before) ? null : gitService.repoPath(before);
        if (RepoType.of(before.getRepoType()) != RepoType.SVN) {
            Path oldBare = gitService.barePath(before.getId());
            if (!samePath(oldBare, currentSource)) {
                gitService.deleteRecursively(oldBare);
            }
        }
        if (gitService.isRemote(before)) {
            Path oldWorkspace = gitService.workspacePath(before);
            if (!samePath(oldWorkspace, currentSource) && !samePath(oldWorkspace, oldSource)) {
                gitService.deleteRecursively(oldWorkspace);
            }
        }
    }

    /** 远程项目改名：best-effort 移动旧目录到新目录；busy/失败仅告警。 */
    private void moveWorkspaceQuietly(Project before, Project current) {
        try {
            Path old = gitService.workspacePath(before);
            Path target = gitService.workspacePath(current);
            if (!java.nio.file.Files.isDirectory(old) || java.nio.file.Files.exists(target)
                    || samePath(old, target)) {
                return;
            }
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.move(old, target);
            log.info("项目改名移动工作空间 {} -> {}", old, target);
        } catch (Exception e) {
            log.warn("项目改名移动工作空间失败，将按新名重建: {}", e.getMessage());
        }
    }

    /** best-effort 清理 <workspaceRoot> 直接子目录 {id}_*（NOFOLLOW、非符号链接、排除 FILE_PATH 源路径）。 */
    private void cleanupIdStarDirs(Long projectId, Path protectedSource) {
        try {
            Path root = gitService.workspaceRoot();
            if (!java.nio.file.Files.isDirectory(root)) {
                return;
            }
            String prefix = projectId + "_";
            try (java.nio.file.DirectoryStream<Path> stream = java.nio.file.Files.newDirectoryStream(root)) {
                for (Path child : stream) {
                    String name = child.getFileName().toString();
                    if (!name.startsWith(prefix)
                            || !java.nio.file.Files.isDirectory(child, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || java.nio.file.Files.isSymbolicLink(child)) {
                        continue;
                    }
                    if (samePath(child, protectedSource)) {
                        continue;
                    }
                    gitService.deleteRecursively(child);
                }
            }
        } catch (Exception e) {
            log.warn("清理工作空间旧目录失败 id={}: {}", projectId, e.getMessage());
        }
    }

    private boolean samePath(Path a, Path b) {
        if (a == null || b == null) {
            return false;
        }
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    private Project copyOf(Project source) {
        Project copy = new Project();
        copy.setId(source.getId());
        copy.setName(source.getName());
        copy.setRepoUrl(source.getRepoUrl());
        copy.setRepoType(source.getRepoType());
        copy.setCredentialId(source.getCredentialId());
        copy.setBaseBranch(source.getBaseBranch());
        copy.setAutoPush(source.getAutoPush());
        return copy;
    }

    private Path initRoot() {
        String home = props.getHome();
        Path base = home == null || home.isBlank() ? Paths.get("") : Paths.get(home);
        return base.toAbsolutePath().normalize().resolve(props.getInit().getDir());
    }

    private void refreshMetaQuietly(Project project) {
        try {
            RepoProvider provider = repoProviders.forProject(project);
            if (provider.isSvn()) {
                BranchInfo meta = provider.latestMeta(project, project.getBaseBranch());
                if (meta == null) {
                    return;
                }
                ZoneId zone = ZoneId.of(props.getScheduler().getTimezone());
                if (meta.epochSeconds() > 0) {
                    project.setLastActivityAt(LocalDateTime.ofInstant(
                            Instant.ofEpochSecond(meta.epochSeconds()), zone));
                }
                project.setLastCommitAuthor(meta.author());
                project.setUpdatedAt(LocalDateTime.now());
                repository.save(project);
                return;
            }
            List<BranchInfo> branches = branchCacheService == null
                    ? gitService.listBranches(project) : branchCacheService.refresh(project);
            if (branches.isEmpty()) {
                return;
            }
            BranchInfo latest = branches.stream()
                    .filter(b -> project.getBaseBranch().equals(b.name()))
                    .findFirst()
                    .orElse(branches.get(0));
            ZoneId zone = ZoneId.of(props.getScheduler().getTimezone());
            project.setLastActivityAt(LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(latest.epochSeconds()), zone));
            project.setLastCommitAuthor(latest.author());
            project.setUpdatedAt(LocalDateTime.now());
            repository.save(project);
        } catch (Exception e) {
            log.warn("刷新项目元数据失败: {}", project.getId(), e);
        }
    }

    private Map<String, Object> view(Project project) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", project.getId());
        map.put("name", project.getName());
        map.put("repoUrl", project.getRepoUrl());
        map.put("repoType", project.getRepoType());
        map.put("credentialId", project.getCredentialId());
        map.put("baseBranch", project.getBaseBranch());
        map.put("autoPush", RepoType.SVN.name().equals(project.getRepoType())
                || project.getAutoPush() == null || project.getAutoPush());
        map.put("enabled", project.getEnabled());
        map.put("deletedAt", project.getDeletedAt());
        map.put("lastActivityAt", project.getLastActivityAt());
        map.put("lastCommitAuthor", project.getLastCommitAuthor());
        map.put("createdAt", project.getCreatedAt());
        map.put("updatedAt", project.getUpdatedAt());
        map.put("ownerId", project.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : project.getOwnerId());
        map.put("ownerName", ownerService.ownerName(project.getOwnerId()));
        map.put("busy", isBusy(project.getId()));
        map.put("queuedCount", (int) taskRepository.findByProjectIdAndStatusOrderByIdAsc(
                project.getId(), TaskEnums.TaskStatus.QUEUED.name()).stream()
                .filter(t -> canAccessTaskEnvironment(t.getEnvironmentId()))
                .count());
        return map;
    }
}
