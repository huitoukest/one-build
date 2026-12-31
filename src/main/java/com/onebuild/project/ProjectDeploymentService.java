package com.onebuild.project;

import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentAccess;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 项目部署环境指针与选入分支持久化。
 *
 * <p>按“项目+环境”联合键隔离，所有用户共享；不修改任务表与配置表结构。
 */
@Service
public class ProjectDeploymentService {

    private static final Long ACTIVE_BATCH = 0L;
    private static final String STATUS_SUCCESS = "SUCCESS";

    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository stepRepository;
    private final MergeTaskRepository taskRepository;
    private final ProjectDeploymentStateRepository stateRepository;
    private final ProjectEnvironmentSelectionRepository selectionRepository;
    private final AppProperties props;
    private final OwnerService ownerService;

    public ProjectDeploymentService(ProjectRepository projectRepository,
                                     EnvironmentRepository environmentRepository,
                                     TriggerConfigRepository configRepository,
                                     TriggerStepRepository stepRepository,
                                     MergeTaskRepository taskRepository,
                                     ProjectDeploymentStateRepository stateRepository,
                                     ProjectEnvironmentSelectionRepository selectionRepository,
                                     AppProperties props,
                                     OwnerService ownerService) {
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.configRepository = configRepository;
        this.stepRepository = stepRepository;
        this.taskRepository = taskRepository;
        this.stateRepository = stateRepository;
        this.selectionRepository = selectionRepository;
        this.props = props;
        this.ownerService = ownerService;
    }

    /**
     * 部署上下文：当前环境指针、该环境选入、该环境最近成功任务。
     *
     * <p>无当前指针（或指针失效）时取第一个可用部署环境；不写库。
     *
     * @param projectId 项目 ID
     * @return 上下文视图
     */
    @Transactional(readOnly = true)
    public Map<String, Object> deploymentContext(Long projectId) {
        return deploymentContext(projectId, null);
    }

    /**
     * 部署上下文；显式 environmentId 优先于当前环境指针（用于按环境刷新，避免指针分叉时串环境）。
     *
     * @param projectId 项目 ID
     * @param environmentId 指定环境（可为 null）
     * @return 上下文视图
     */
    @Transactional(readOnly = true)
    public Map<String, Object> deploymentContext(Long projectId, Long environmentId) {
        requireProject(projectId);
        Long storedCurrent = currentEnvironmentId(projectId);
        Set<Long> configured = configuredEnvironmentIds(projectId);
        Long effective;
        if (environmentId != null && configured.contains(environmentId)) {
            effective = environmentId;
        } else {
            effective = (storedCurrent != null && configured.contains(storedCurrent))
                    ? storedCurrent : firstSelectableEnvironmentId(projectId);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("currentEnvironmentId", effective);
        result.put("selection", selectionView(effective,
                effective == null ? null : selectionRepository
                        .findByProjectIdAndEnvironmentId(projectId, effective).orElse(null)));
        result.put("lastSuccess", lastSuccessView(effective == null ? null : taskRepository
                .findFirstByProjectIdAndEnvironmentIdAndStatusOrderByFinishedAtDesc(
                        projectId, effective, STATUS_SUCCESS).orElse(null)));
        result.put("lastTask", lastTaskView(effective == null ? null : taskRepository
                .findFirstByProjectIdAndEnvironmentIdOrderByIdDesc(projectId, effective)
                .orElse(null)));
        return result;
    }

    /**
     * 保存当前部署环境指针（所有人共享）。
     *
     * @param projectId 项目 ID
     * @param environmentId 环境 ID
     * @return 保存后的当前环境指针
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> setCurrentEnvironment(Long projectId, Long environmentId) {
        requireActive(projectId);
        if (environmentId == null) {
            throw ApiException.badRequest("环境ID不能为空");
        }
        requireDeploymentEnvironment(projectId, environmentId);
        ProjectDeploymentState state = stateRepository.findById(projectId)
                .orElseGet(ProjectDeploymentState::new);
        state.setProjectId(projectId);
        state.setCurrentEnvironmentId(environmentId);
        state.setUpdatedBy(CurrentUser.username());
        state.setUpdatedAt(LocalDateTime.now());
        stateRepository.save(state);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("currentEnvironmentId", environmentId);
        result.put("updatedBy", state.getUpdatedBy());
        result.put("updatedAt", state.getUpdatedAt());
        return result;
    }

    /**
     * 读取某环境的选入；无记录返回空数组。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getSelection(Long projectId, Long environmentId) {
        requireProject(projectId);
        if (environmentId == null) {
            throw ApiException.badRequest("环境ID不能为空");
        }
        requireEnvironmentAccess(environmentId);
        return selectionView(environmentId, selectionRepository
                .findByProjectIdAndEnvironmentId(projectId, environmentId).orElse(null));
    }

    /**
     * 保存某环境的选入（所有人共享）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> putSelection(Long projectId, Long environmentId,
                                            List<String> sourceBranches) {
        Project project = requireActive(projectId);
        if (environmentId == null) {
            throw ApiException.badRequest("环境ID不能为空");
        }
        requireDeploymentEnvironment(projectId, environmentId);
        List<String> normalized = normalize(project, sourceBranches);
        ProjectEnvironmentSelection selection = selectionRepository
                .findByProjectIdAndEnvironmentId(projectId, environmentId)
                .orElseGet(ProjectEnvironmentSelection::new);
        selection.setProjectId(projectId);
        selection.setEnvironmentId(environmentId);
        selection.setSourceBranches(String.join(",", normalized));
        selection.setUpdatedBy(CurrentUser.username());
        selection.setUpdatedAt(LocalDateTime.now());
        selectionRepository.save(selection);
        return selectionView(environmentId, selection);
    }

    /**
     * 某环境最近成功任务的来源分支；没有返回空结构。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> lastSuccess(Long projectId, Long environmentId) {
        requireProject(projectId);
        if (environmentId == null) {
            throw ApiException.badRequest("环境ID不能为空");
        }
        requireEnvironmentAccess(environmentId);
        return lastSuccessView(taskRepository
                .findFirstByProjectIdAndEnvironmentIdAndStatusOrderByFinishedAtDesc(
                        projectId, environmentId, STATUS_SUCCESS).orElse(null));
    }

    /**
     * 当前环境指针（原值，可能为 null）。
     */
    @Transactional(readOnly = true)
    public Long currentEnvironmentId(Long projectId) {
        return stateRepository.findById(projectId)
                .map(ProjectDeploymentState::getCurrentEnvironmentId).orElse(null);
    }

    /**
     * 当前环境的有效 ID（含首次可用回退，不写库）。
     */
    @Transactional(readOnly = true)
    public Long resolvedEnvironmentId(Long projectId) {
        Long stored = currentEnvironmentId(projectId);
        if (stored != null && configuredEnvironmentIds(projectId).contains(stored)) {
            return stored;
        }
        return firstSelectableEnvironmentId(projectId);
    }

    /**
     * 当前环境的最后选入人；供 operators 优先使用。
     */
    @Transactional(readOnly = true)
    public String selectionUpdatedBy(Long projectId, Long environmentId) {
        if (environmentId == null) {
            return null;
        }
        return selectionRepository.findByProjectIdAndEnvironmentId(projectId, environmentId)
                .map(ProjectEnvironmentSelection::getUpdatedBy).orElse(null);
    }

    private Map<String, Object> selectionView(Long environmentId,
                                              ProjectEnvironmentSelection selection) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("environmentId", environmentId);
        result.put("sourceBranches", selection == null ? List.of()
                : toBranches(selection.getSourceBranches()));
        result.put("updatedBy", selection == null ? null : selection.getUpdatedBy());
        result.put("updatedAt", selection == null ? null : selection.getUpdatedAt());
        return result;
    }

    private Map<String, Object> lastSuccessView(MergeTask task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task == null ? null : task.getId());
        result.put("sourceBranches", task == null ? List.of() : toBranches(task.getSourceBranches()));
        result.put("autoBranch", task == null ? null : task.getAutoBranch());
        result.put("finishedAt", task == null ? null : task.getFinishedAt());
        return result;
    }

    /**
     * 最近一次任务（含失败/冲突），用于解释“当前目标分支”来自哪次尝试。
     */
    private Map<String, Object> lastTaskView(MergeTask task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task == null ? null : task.getId());
        result.put("status", task == null ? null : task.getStatus());
        result.put("stage", task == null ? null : task.getStage());
        result.put("failedStage", task == null ? null : task.getFailedStage());
        result.put("message", task == null ? null : task.getMessage());
        result.put("errorMsg", task == null ? null : task.getErrorMsg());
        result.put("conflictBranch", task == null ? null : task.resolvedConflictBranch());
        result.put("conflictSource", task == null ? null : task.getConflictSource());
        result.put("conflictFiles", task == null ? null : task.getConflictFiles());
        result.put("baseRevision", task == null ? null : task.getBaseRevision());
        result.put("targetRevision", task == null ? null : task.getTargetRevision());
        result.put("triggerRevision", task == null ? null : task.getTriggerRevision());
        result.put("triggerEventType", task == null ? null : task.getTriggerEventType());
        result.put("forceCancelled", task != null && Boolean.TRUE.equals(task.getForceCancelled()));
        result.put("verifyAttempts", task == null ? null : task.getVerifyAttempts());
        result.put("lastVerifyStatus", task == null ? null : task.getLastVerifyStatus());
        result.put("lastVerifyMessage", task == null ? null : task.getLastVerifyMessage());
        result.put("autoBranch", task == null ? null : task.getAutoBranch());
        result.put("sourceBranches", task == null ? List.of() : toBranches(task.getSourceBranches()));
        result.put("environmentId", task == null ? null : task.getEnvironmentId());
        String environmentName = null;
        if (task != null && task.getEnvironmentId() != null) {
            environmentName = environmentRepository
                    .findByIdAndDeletedAtIsNull(task.getEnvironmentId())
                    .map(Environment::getName).orElse(null);
        }
        result.put("environmentName", environmentName);
        result.put("createdAt", task == null ? null : task.getCreatedAt());
        result.put("finishedAt", task == null ? null : task.getFinishedAt());
        return result;
    }

    private List<String> normalize(Project project, List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        boolean svn = com.onebuild.project.RepoType.of(project.getRepoType())
                == com.onebuild.project.RepoType.SVN;
        Set<String> distinct = new LinkedHashSet<>();
        for (String branch : raw) {
            if (branch != null && !branch.isBlank()) {
                distinct.add(svn ? com.onebuild.svn.SvnPaths.normalize(branch) : branch.trim());
            }
        }
        List<String> sorted = new ArrayList<>(distinct);
        Collections.sort(sorted);
        int max = props.getMerge().getMaxBranches();
        if (sorted.size() > max) {
            throw ApiException.badRequest((svn ? "来源路径" : "来源分支") + "最多 " + max + " 个");
        }
        if (svn) {
            String base = com.onebuild.svn.SvnPaths.normalize(project.getBaseBranch());
            if (sorted.contains(base)) {
                throw ApiException.badRequest("基准路径不能作为来源路径");
            }
        }
        return sorted;
    }

    private List<String> toBranches(String joined) {
        if (joined == null || joined.isBlank()) {
            return List.of();
        }
        List<String> branches = new ArrayList<>();
        for (String branch : joined.split(",")) {
            if (!branch.isBlank()) {
                branches.add(branch.trim());
            }
        }
        return branches;
    }

    /**
     * 已配置步骤的部署环境（有活跃配置且有启用步骤）。
     */
    private Set<Long> configuredEnvironmentIds(Long projectId) {
        Set<Long> ids = new LinkedHashSet<>();
        for (TriggerConfig config : configRepository
                .findByProjectIdAndDeleteBatchIdOrderByIdAsc(projectId, ACTIVE_BATCH)) {
            Environment environment = environmentRepository
                    .findByIdAndDeletedAtIsNull(config.getEnvironmentId()).orElse(null);
            if (environment == null || !EnvironmentAccess.canAccess(environment, ownerService)) {
                continue;
            }
            long steps = stepRepository
                    .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(
                            config.getId(), ACTIVE_BATCH)
                    .stream().filter(s -> Boolean.TRUE.equals(s.getEnabled())).count();
            if (steps > 0) {
                ids.add(environment.getId());
            }
        }
        return ids;
    }

    private Long firstSelectableEnvironmentId(Long projectId) {
        for (TriggerConfig config : configRepository
                .findByProjectIdAndDeleteBatchIdOrderByIdAsc(projectId, ACTIVE_BATCH)) {
            Environment environment = environmentRepository
                    .findByIdAndDeletedAtIsNull(config.getEnvironmentId()).orElse(null);
            if (environment == null || !Boolean.TRUE.equals(environment.getEnabled())
                    || !Boolean.TRUE.equals(config.getEnabled())
                    || !EnvironmentAccess.canAccess(environment, ownerService)) {
                continue;
            }
            long steps = stepRepository
                    .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(
                            config.getId(), ACTIVE_BATCH)
                    .stream().filter(s -> Boolean.TRUE.equals(s.getEnabled())).count();
            if (steps > 0) {
                return environment.getId();
            }
        }
        return null;
    }

    private void requireDeploymentEnvironment(Long projectId, Long environmentId) {
        Environment environment = environmentRepository
                .findByIdAndDeletedAtIsNull(environmentId).orElse(null);
        if (environment == null) {
            throw ApiException.badRequest("环境不存在");
        }
        if (!EnvironmentAccess.canAccess(environment, ownerService)) {
            throw ApiException.forbidden("仅管理员可访问该环境");
        }
        TriggerConfig config = configRepository
                .findByProjectIdAndEnvironmentIdAndDeleteBatchId(
                        projectId, environmentId, ACTIVE_BATCH).orElse(null);
        if (config == null) {
            throw ApiException.badRequest("环境不属于该项目的部署环境");
        }
        long steps = stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(config.getId(), ACTIVE_BATCH)
                .stream().filter(s -> Boolean.TRUE.equals(s.getEnabled())).count();
        if (steps == 0) {
            throw ApiException.badRequest("环境没有步骤配置");
        }
    }

    private void requireProject(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        requireAdminAccess(project);
    }

    private Project requireActive(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        if (!Boolean.TRUE.equals(project.getEnabled())) {
            throw ApiException.badRequest("项目已禁用");
        }
        requireAdminAccess(project);
        return project;
    }

    /** 显式环境查询的可见性/归属守卫；环境不存在时保持原空视图语义。 */
    private void requireEnvironmentAccess(Long environmentId) {
        Environment environment = environmentRepository.findById(environmentId).orElse(null);
        if (environment != null && !EnvironmentAccess.canAccess(environment, ownerService)) {
            throw ApiException.forbidden("仅管理员可访问该环境");
        }
    }

    private void requireAdminAccess(Project project) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该项目");
        }
    }
}
