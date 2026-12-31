package com.onebuild.task;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PageResult;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentAccess;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.BranchNamingService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnPaths;
import com.onebuild.trigger.StepCatalogService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.verify.VerificationConfig;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class TaskService {

    private static final Set<String> TERMINAL = TaskEnums.TERMINAL_STATUSES;

    /** result 分组别名：status 参数存在时优先，不走分组。 */
    private static final Map<String, Set<String>> RESULT_GROUPS = Map.of(
            "RUNNING", Set.of("QUEUED", "PENDING", "INITIALIZING", "MERGING", "PUSHING", "MERGED",
                    "PREPARING", "EXECUTING", "VERIFYING"),
            "SUCCESS", Set.of("SUCCESS"),
            "FAILED", Set.of("FAILED", "TIMEOUT", "CONFLICT", "INTERRUPTED"),
            "CANCELLED", Set.of("CANCELLED"));

    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository stepRepository;
    private final StepCatalogService stepCatalogService;
    private final MergeTaskRepository taskRepository;
    private final TaskStepRepository taskStepRepository;
    private final TaskLogRepository logRepository;
    private final BranchNamingService branchNamingService;
    private final ProjectLockService projectLockService;
    private final TaskQueueService taskQueueService;
    private final TriggerParamsService triggerParamsService;
    private final TaskRuntime runtime;
    private final AuditService auditService;
    private final OwnerService ownerService;
    private final TaskStateGuard stateGuard;
    private final AppProperties props;

    public TaskService(ProjectRepository projectRepository, EnvironmentRepository environmentRepository,
                       TriggerConfigRepository configRepository, TriggerStepRepository stepRepository,
                       StepCatalogService stepCatalogService,
                       MergeTaskRepository taskRepository, TaskStepRepository taskStepRepository,
                       TaskLogRepository logRepository,
                       BranchNamingService branchNamingService, ProjectLockService projectLockService,
                       TaskQueueService taskQueueService, TriggerParamsService triggerParamsService,
                       TaskRuntime runtime,
                       AuditService auditService, OwnerService ownerService,
                       TaskStateGuard stateGuard, AppProperties props) {
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.configRepository = configRepository;
        this.stepRepository = stepRepository;
        this.stepCatalogService = stepCatalogService;
        this.taskRepository = taskRepository;
        this.taskStepRepository = taskStepRepository;
        this.logRepository = logRepository;
        this.branchNamingService = branchNamingService;
        this.projectLockService = projectLockService;
        this.taskQueueService = taskQueueService;
        this.triggerParamsService = triggerParamsService;
        this.runtime = runtime;
        this.auditService = auditService;
        this.ownerService = ownerService;
        this.stateGuard = stateGuard;
        this.props = props;
    }

    public Map<String, Object> createMergeTask(Long projectId, List<String> sources) {
        Project project = requireProject(projectId);
        requireAdminProjectAccess(project);
        List<String> normalized = validateSources(project, sources, false);
        String autoBranch = branchNamingService.compute(project, normalized);
        MergeTask task = new MergeTask();
        task.setTaskType(TaskEnums.TaskType.MERGE.name());
        task.setProjectId(projectId);
        task.setBaseBranch(project.getBaseBranch());
        task.setSourceBranches(String.join(",", normalized));
        task.setAutoBranch(autoBranch);
        task.setStatus(TaskEnums.TaskStatus.PENDING.name());
        task.setStepTotal(0);
        task.setStepCurrent(0);
        task.setCreatedAt(LocalDateTime.now());
        Long ownerId = ownerService.currentOwnerId();
        task.setCreatedBy(ownerId == null ? 0L : ownerId);
        task.setCreatedByName(CurrentUser.username());
        taskQueueService.submit(task, ownerId);
        auditService.record("CREATE", "TASK", String.valueOf(task.getId()),
                "新建合并任务：项目 " + projectId + "，来源 " + String.join(",", normalized));
        return view(task);
    }

    public Map<String, Object> createTriggerTask(Long projectId, Long environmentId, List<String> sources) {
        return createTriggerTaskInternal(projectId, environmentId, sources, null, null);
    }

    /** 手动参数化触发：params 为可选 JSON 对象，规范化后入库并注入 OB_TRIGGER_PARAMS。 */
    public Map<String, Object> createTriggerTask(Long projectId, Long environmentId,
                                                 List<String> sources, Object params) {
        return createTriggerTaskInternal(projectId, environmentId, sources, null, params);
    }

    /** 由触发规则/事件/开放 API 创建 TRIGGER 任务；ctx 写入任务触发来源并供 OB_TRIGGER_* 注入。 */
    public Map<String, Object> createTriggerTaskFromRule(Long projectId, Long environmentId,
                                                         List<String> sources, TriggerTaskContext ctx) {
        return createTriggerTaskInternal(projectId, environmentId, sources, ctx, null);
    }

    private Map<String, Object> createTriggerTaskInternal(Long projectId, Long environmentId,
                                                           List<String> sources, TriggerTaskContext ctx,
                                                           Object manualParams) {
        Project project = requireProject(projectId);
        requireAdminProjectAccess(project);
        String paramsJson = ctx == null
                ? triggerParamsService.normalize(manualParams)
                : triggerParamsService.normalize(ctx.paramsJson());
        Environment environment = environmentRepository.findByIdAndDeletedAtIsNull(environmentId)
                .orElseThrow(() -> ApiException.badRequest("环境不存在"));
        if (!EnvironmentAccess.canAccess(environment, ownerService)) {
            throw ApiException.forbidden("仅管理员可部署该环境");
        }
        if (!Boolean.TRUE.equals(environment.getEnabled())) {
            throw ApiException.badRequest("环境已停用");
        }
        TriggerConfig config = configRepository
                .findByProjectIdAndEnvironmentIdAndDeleteBatchId(projectId, environmentId, 0L)
                .orElseThrow(() -> ApiException.badRequest("该项目+环境尚未配置触发步骤"));
        if (!Boolean.TRUE.equals(config.getEnabled())) {
            throw ApiException.badRequest("触发配置已停用");
        }
        // 来源为空表示直接部署基分支（master）；仅触发允许为空，纯合并任务仍要求至少一个来源
        List<String> normalized = validateSources(project, sources, true);
        // 统一执行计划：含内置 AUTO1/AUTO2（恒在）、条件 AUTO3、启用用户步骤；AUTO 参与校验/计数
        List<StepCatalogService.PlannedStep> plans = stepCatalogService.resolvePlan(
                config, project, !normalized.isEmpty());
        if (plans.isEmpty()) {
            throw ApiException.badRequest("触发配置至少需要一个可执行步骤");
        }
        for (StepCatalogService.PlannedStep plan : plans) {
            String type = plan.step().getStepType();
            if (!TaskEnums.StepType.SCRIPT.name().equals(type)
                    && !TaskEnums.StepType.AUTO.name().equals(type)) {
                throw ApiException.badRequest("Sprint1 仅支持 SCRIPT / AUTO 步骤");
            }
        }
        String autoBranch = normalized.isEmpty()
                ? project.getBaseBranch()
                : branchNamingService.compute(project, normalized);
        MergeTask task = new MergeTask();
        task.setTaskType(TaskEnums.TaskType.TRIGGER.name());
        task.setProjectId(projectId);
        task.setEnvironmentId(environmentId);
        task.setBaseBranch(project.getBaseBranch());
        task.setSourceBranches(String.join(",", normalized));
        task.setAutoBranch(autoBranch);
        task.setStatus(TaskEnums.TaskStatus.PENDING.name());
        task.setStepTotal(plans.size());
        task.setStepCurrent(0);
        task.setOverallTimeoutSeconds(config.getOverallTimeoutSeconds() == null
                ? props.getTrigger().getDefaultOverallTimeoutSeconds() : config.getOverallTimeoutSeconds());
        task.setCreatedAt(LocalDateTime.now());
        Long ownerId = ownerService.currentOwnerId();
        task.setCreatedBy(ownerId == null ? 0L : ownerId);
        task.setCreatedByName(CurrentUser.username());
        task.setTriggerParams(paramsJson);
        if (ctx == null) {
            task.setTriggerSource("MANUAL");
            task.setTriggerActor(CurrentUser.username());
        } else {
            task.setTriggerSource(ctx.source());
            task.setTriggerRuleId(ctx.ruleId());
            task.setTriggerRuleName(ctx.ruleName());
            task.setTriggerEventType(ctx.eventType());
            task.setTriggerBranch(ctx.branch());
            task.setTriggerTag(ctx.tag());
            task.setTriggerCommitSha(ctx.commitSha());
            task.setTriggerActor(ctx.actor());
            task.setTriggerMrId(ctx.mrId());
            task.setTriggerDeliveryId(ctx.deliveryId());
            task.setTriggerRevision(ctx.revision());
            task.setTriggerChangedPaths(ctx.changedPaths());
        }
        taskQueueService.submit(task, ownerId);
        auditService.record("CREATE", "TASK", String.valueOf(task.getId()),
                "新建部署任务：项目 " + projectId + "，环境 " + environmentId + "，来源 "
                        + String.join(",", normalized)
                        + "，triggerSource=" + task.getTriggerSource()
                        + (ctx != null && ctx.ruleId() != null ? "，ruleId=" + ctx.ruleId() : ""));
        return view(task);
    }

    public void cancel(Long taskId) {
        MergeTask task = get(taskId);
        if (TERMINAL.contains(task.getStatus())) {
            throw ApiException.badRequest("任务已处于终态，无法取消");
        }
        requireTaskAdminAccess(task);
        if (TaskEnums.TaskStatus.QUEUED.name().equals(task.getStatus())) {
            stateGuard.cancelQueued(taskId, LocalDateTime.now());
            return;
        }
        runtime.markCancel(taskId);
        runtime.kill(taskId);
    }

    /** 管理员强制取消非终态任务：行锁内原子置终态、立即释放项目锁并写审计。 */
    public void forceCancel(Long taskId, String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty() || trimmed.length() > 500) {
            throw ApiException.badRequest("强制取消原因必填且不超过 500 字符");
        }
        if (!CurrentUser.isAdmin() && !ownerService.isSystemOrSuperAdmin()) {
            throw ApiException.forbidden("仅管理员可强制取消任务");
        }
        MergeTask task = taskRepository.findById(taskId).orElse(null);
        if (task != null) {
            requireTaskAdminAccess(task);
        }
        String message = truncate("强制取消: " + trimmed, 2048);
        TaskStateGuard.ForceCancelResult outcome = stateGuard.forceCancel(
                taskId, message, LocalDateTime.now());
        runtime.markCancel(taskId);
        runtime.kill(taskId);
        projectLockService.release(outcome.projectId(), taskId);
        auditService.record("FORCE_CANCEL", "TASK", String.valueOf(taskId),
                "强制取消任务；项目 " + outcome.projectId() + "；原状态 " + outcome.previousStatus()
                        + "；原因：" + trimmed);
    }

    public PageResult<Map<String, Object>> list(Long projectId, Long environmentId, String type,
                                                String status, String result, String keyword, String branch,
                                                int page, int size) {
        Set<Long> visibleProjectIds = null;
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            Long ownerId = ownerService.currentUserId();
            if (ownerId == null) {
                return new PageResult<>(0L, page, size, List.of());
            }
            visibleProjectIds = projectRepository.findByOwnerIdOrderByIdDesc(ownerId).stream()
                    .map(Project::getId).collect(java.util.stream.Collectors.toSet());
            if (visibleProjectIds.isEmpty()) {
                return new PageResult<>(0L, page, size, List.of());
            }
        }
        List<Long> keywordProjectIds = null;
        if (keyword != null && !keyword.isBlank()) {
            keywordProjectIds = projectRepository.findByNameContainingIgnoreCase(keyword.trim())
                    .stream().map(Project::getId).toList();
        }
        List<Long> projectIds = keywordProjectIds;
        Set<Long> scopeProjectIds = visibleProjectIds;
        Set<Long> hiddenEnvIds = null;
        if (!CurrentUser.isAdmin() && !ownerService.isSystemOrSuperAdmin()) {
            hiddenEnvIds = environmentRepository.findAll().stream()
                    .filter(e -> Boolean.TRUE.equals(e.getAdminOnly()))
                    .map(Environment::getId)
                    .collect(java.util.stream.Collectors.toSet());
        }
        Set<Long> hiddenEnvironmentIds = hiddenEnvIds;
        Specification<MergeTask> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (scopeProjectIds != null) {
                predicates.add(root.get("projectId").in(scopeProjectIds));
            }
            if (projectId != null) {
                predicates.add(cb.equal(root.get("projectId"), projectId));
            }
            if (projectIds != null) {
                if (projectIds.isEmpty()) {
                    return cb.disjunction();
                }
                predicates.add(root.get("projectId").in(projectIds));
            }
            if (environmentId != null) {
                predicates.add(cb.equal(root.get("environmentId"), environmentId));
            }
            if (type != null && !type.isBlank()) {
                predicates.add(cb.equal(root.get("taskType"), type));
            }
            if (status != null && !status.isBlank()) {
                predicates.add(cb.equal(root.get("status"), status));
            } else if (result != null && !result.isBlank()) {
                Set<String> statuses = RESULT_GROUPS.get(result.trim().toUpperCase(Locale.ROOT));
                if (statuses == null) {
                    return cb.disjunction();
                }
                predicates.add(root.get("status").in(statuses));
            }
            if (branch != null && !branch.isBlank()) {
                String like = "%" + branch.trim() + "%";
                predicates.add(cb.or(
                        cb.like(root.get("sourceBranches"), like),
                        cb.like(root.get("autoBranch"), like)));
            }
            if (hiddenEnvironmentIds != null && !hiddenEnvironmentIds.isEmpty()) {
                predicates.add(cb.or(cb.isNull(root.get("environmentId")),
                        cb.not(root.get("environmentId").in(hiddenEnvironmentIds))));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<MergeTask> pageResult = taskRepository.findAll(spec,
                PageRequest.of(Math.max(0, page), Math.max(1, size),
                        Sort.by(Sort.Direction.DESC, "createdAt")));
        return new PageResult<>(pageResult.getTotalElements(), page, size,
                pageResult.getContent().stream().map(this::view).toList());
    }

    public Map<String, Object> detail(Long taskId) {
        MergeTask task = get(taskId);
        List<TaskStep> steps = taskStepRepository.findByTaskIdOrderByStepIndexAsc(taskId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task", view(task));
        result.put("steps", steps.stream().map(this::stepView).toList());
        return result;
    }

    public List<Map<String, Object>> logs(Long taskId, Integer stepIndex, Long afterId, int limit) {
        get(taskId); // 校验任务存在与归属可见性（普通管理员仅本人归属项目/任务）
        long after = afterId == null ? 0L : afterId;
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 3000)));
        List<TaskLog> logs = (stepIndex == null)
                ? logRepository.findByTaskIdAndIdGreaterThanOrderByIdAsc(taskId, after, page)
                : logRepository.findByTaskIdAndStepIndexAndIdGreaterThanOrderByIdAsc(
                        taskId, stepIndex, after, page);
        return logs.stream().map(l -> {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", l.getId());
            map.put("stepIndex", l.getStepIndex());
            map.put("step", l.getStep());
            map.put("level", l.getLevel());
            map.put("content", l.getContent());
            map.put("createdAt", l.getCreatedAt());
            return map;
        }).toList();
    }

    public MergeTask get(Long taskId) {
        MergeTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> ApiException.notFound("任务不存在"));
        requireTaskReadAccess(task);
        return task;
    }

    private void requireAdminProjectAccess(Project project) {
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("普通管理员仅可操作归属本人的项目");
        }
    }

    /** 普通管理员仅可访问本人归属项目/本人发起的任务；普通用户保持既有全局任务/日志查看；超管/系统全量。 */
    private void requireTaskReadAccess(MergeTask task) {
        if (ownerService.isSystemOrSuperAdmin() || CurrentUser.isSuperAdmin()) {
            return;
        }
        if (!CurrentUser.isAdmin()) {
            requireUserTaskEnvironmentVisible(task);
            return;
        }
        if (CurrentUser.username().equals(task.getCreatedByName())) {
            return;
        }
        Project project = projectRepository.findById(task.getProjectId()).orElse(null);
        if (project == null || !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该任务");
        }
    }

    private void requireUserTaskEnvironmentVisible(MergeTask task) {
        if (task.getEnvironmentId() == null) {
            return;
        }
        Environment environment = environmentRepository.findById(task.getEnvironmentId()).orElse(null);
        if (environment != null && !EnvironmentAccess.canSee(environment)) {
            throw ApiException.forbidden("无权限访问该环境任务");
        }
    }

    /** 取消/强制取消权限：超管/系统全量；普通管理员本人项目或本人发起；普通用户仅本人发起。 */
    private void requireTaskAdminAccess(MergeTask task) {
        if (ownerService.isSystemOrSuperAdmin() || CurrentUser.isSuperAdmin()) {
            return;
        }
        boolean ownTask = CurrentUser.username().equals(task.getCreatedByName());
        if (CurrentUser.isAdmin()) {
            if (ownTask) {
                return;
            }
            Project project = projectRepository.findById(task.getProjectId()).orElse(null);
            if (project != null && ownerService.canManageOwned(project.getOwnerId())) {
                return;
            }
            throw ApiException.forbidden("普通管理员仅可取消本人归属项目/任务");
        }
        requireUserTaskEnvironmentVisible(task);
        if (!ownTask) {
            throw ApiException.forbidden("普通用户只能取消自己发起的任务");
        }
    }

    private Project requireProject(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.badRequest("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.badRequest("项目已在回收站");
        }
        if (!Boolean.TRUE.equals(project.getEnabled())) {
            throw ApiException.badRequest("项目已停用");
        }
        return project;
    }

    private List<String> validateSources(Project project, List<String> sources, boolean allowEmpty) {
        boolean svn = RepoType.of(project.getRepoType()) == RepoType.SVN;
        List<String> raw = sources == null ? List.of() : sources;
        List<String> normalized;
        if (svn) {
            normalized = raw.stream().filter(s -> s != null && !s.isBlank())
                    .map(SvnPaths::normalize).distinct().sorted().toList();
        } else {
            normalized = branchNamingService.normalize(raw);
        }
        if (normalized.isEmpty()) {
            if (!allowEmpty) {
                throw ApiException.badRequest(svn ? "至少选择一个来源路径" : "至少选择一个来源分支");
            }
            return normalized;
        }
        if (normalized.size() > props.getMerge().getMaxBranches()) {
            throw ApiException.badRequest((svn ? "来源路径" : "来源分支") + "数量超过上限: "
                    + props.getMerge().getMaxBranches());
        }
        String base = svn ? SvnPaths.normalize(project.getBaseBranch()) : project.getBaseBranch();
        if (normalized.contains(base)) {
            throw ApiException.badRequest(svn ? "基准路径不能作为来源路径" : "基准分支不能作为来源分支");
        }
        return normalized;
    }

    private Map<String, Object> view(MergeTask task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", task.getId());
        map.put("taskType", task.getTaskType());
        map.put("projectId", task.getProjectId());
        map.put("environmentId", task.getEnvironmentId());
        map.put("environmentName", task.getEnvironmentId() == null ? null
                : environmentRepository.findById(task.getEnvironmentId())
                        .map(Environment::getName).orElse(null));
        map.put("baseBranch", task.getBaseBranch());
        map.put("sourceBranches", task.getSourceBranches());
        map.put("autoBranch", task.getAutoBranch());
        map.put("status", task.getStatus());
        map.put("stage", task.getStage());
        map.put("failedStage", task.getFailedStage());
        map.put("failedStepIndex", task.getFailedStepIndex());
        map.put("stepTotal", task.getStepTotal());
        map.put("stepCurrent", task.getStepCurrent());
        map.put("message", task.getMessage());
        map.put("errorMsg", task.getErrorMsg());
        map.put("conflictBranch", task.resolvedConflictBranch());
        map.put("detailUrl", task.getDetailUrl());
        map.put("createdAt", task.getCreatedAt());
        map.put("startedAt", task.getStartedAt());
        map.put("mergeFinishedAt", task.getMergeFinishedAt());
        map.put("finishedAt", task.getFinishedAt());
        map.put("autoCommitSha", task.getAutoCommitSha());
        map.put("baseRevision", task.getBaseRevision());
        map.put("targetRevision", task.getTargetRevision());
        map.put("triggerRevision", task.getTriggerRevision());
        map.put("triggerChangedPaths", task.getTriggerChangedPaths());
        map.put("conflictSource", task.getConflictSource());
        map.put("conflictFiles", task.getConflictFiles());
        projectRepository.findById(task.getProjectId()).ifPresentOrElse(p -> {
            map.put("projectRepoType", p.getRepoType());
            map.put("projectRepoUrl", p.getRepoUrl());
        }, () -> {
            map.put("projectRepoType", null);
            map.put("projectRepoUrl", null);
        });
        map.put("createdByName", task.getCreatedByName());
        map.put("forceCancelled", Boolean.TRUE.equals(task.getForceCancelled()));
        map.put("triggerRuleId", task.getTriggerRuleId() == null ? null : String.valueOf(task.getTriggerRuleId()));
        map.put("triggerRuleName", task.getTriggerRuleName());
        map.put("triggerSource", task.getTriggerSource());
        map.put("triggerEventType", task.getTriggerEventType());
        map.put("triggerBranch", task.getTriggerBranch());
        map.put("triggerTag", task.getTriggerTag());
        map.put("triggerCommitSha", task.getTriggerCommitSha());
        map.put("triggerActor", task.getTriggerActor());
        map.put("triggerMrId", task.getTriggerMrId());
        map.put("triggerDeliveryId", task.getTriggerDeliveryId());
        map.put("triggerParams", triggerParamsService.maskedView(task.getTriggerParams()));
        map.put("queuePosition", taskQueueService.queuePosition(task));
        map.put("verifyAttempts", task.getVerifyAttempts());
        map.put("lastVerifyStatus", task.getLastVerifyStatus());
        map.put("lastVerifyMessage", task.getLastVerifyMessage());
        return map;
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    private Map<String, Object> stepView(TaskStep step) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", step.getId());
        map.put("stepIndex", step.getStepIndex());
        map.put("stepCategory", step.getStepCategory());
        map.put("builtinKey", step.getBuiltinKey());
        map.put("configStepIndex", step.getConfigStepIndex());
        map.put("name", step.getName());
        map.put("stepType", step.getStepType());
        map.put("status", step.getStatus());
        map.put("attempts", step.getAttempts());
        map.put("resultCode", step.getResultCode());
        map.put("exitCode", step.getExitCode());
        map.put("lastStatusCode", step.getLastStatusCode());
        boolean verifyStep = VerificationConfig.MODE_VERIFY_HTTP.equals(step.getStepType());
        map.put("mode", verifyStep ? VerificationConfig.MODE_VERIFY_HTTP : VerificationConfig.MODE_SCRIPT);
        map.put("verify", verifyStep);
        map.put("lastBodyExcerpt", step.getLastBodyExcerpt());
        map.put("startedAt", step.getStartedAt());
        map.put("finishedAt", step.getFinishedAt());
        map.put("durationSeconds", durationSeconds(step));
        map.put("logSize", step.getLogSize());
        return map;
    }

    private Long durationSeconds(TaskStep step) {
        if (step.getStartedAt() == null || step.getFinishedAt() == null) {
            return null;
        }
        return java.time.Duration.between(step.getStartedAt(), step.getFinishedAt()).getSeconds();
    }
}
