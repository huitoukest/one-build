package com.onebuild.cleanup;

import com.onebuild.cleanup.BranchCleanupPolicyService.EffectivePolicy;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.Masking;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import com.onebuild.git.AutoBranch;
import com.onebuild.git.AutoBranchRepository;
import com.onebuild.git.BranchCacheService;
import com.onebuild.git.GitService;
import com.onebuild.git.GitService.BranchRef;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.repo.RepoProvider;
import com.onebuild.repo.RepoProviderRegistry;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskLogWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 自动分支清理核心：dry-run 预览、手动/定时系统锁执行、任务钩子 best-effort 执行。 */
@Service
public class BranchCleanupService {

    private static final Logger log = LoggerFactory.getLogger(BranchCleanupService.class);
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ProjectRepository projectRepository;
    private final GitService gitService;
    private final AutoBranchRepository autoBranchRepository;
    private final BranchCleanupPolicyService policyService;
    private final MergeTaskRepository taskRepository;
    private final ProjectLockRepository lockRepository;
    private final BranchCacheService branchCache;
    private final AppProperties props;
    private final TaskLogWriter logWriter;
    private final ApplicationContext context;
    private final RepoProviderRegistry repoProviders;
    private final OwnerService ownerService;

    public BranchCleanupService(ProjectRepository projectRepository, GitService gitService,
                                AutoBranchRepository autoBranchRepository,
                                BranchCleanupPolicyService policyService,
                                MergeTaskRepository taskRepository,
                                ProjectLockRepository lockRepository,
                                BranchCacheService branchCache,
                                AppProperties props) {
        this(projectRepository, gitService, autoBranchRepository, policyService, taskRepository,
                lockRepository, branchCache, props, null, null, null, null);
    }

    public BranchCleanupService(ProjectRepository projectRepository, GitService gitService,
                                AutoBranchRepository autoBranchRepository,
                                BranchCleanupPolicyService policyService,
                                MergeTaskRepository taskRepository,
                                ProjectLockRepository lockRepository,
                                BranchCacheService branchCache,
                                AppProperties props,
                                TaskLogWriter logWriter,
                                ApplicationContext context) {
        this(projectRepository, gitService, autoBranchRepository, policyService, taskRepository,
                lockRepository, branchCache, props, logWriter, context, null, null);
    }

    /** 兼容既有集成测试构造（无 OwnerService，归属校验跳过）。 */
    public BranchCleanupService(ProjectRepository projectRepository, GitService gitService,
                                AutoBranchRepository autoBranchRepository,
                                BranchCleanupPolicyService policyService,
                                MergeTaskRepository taskRepository,
                                ProjectLockRepository lockRepository,
                                BranchCacheService branchCache,
                                AppProperties props,
                                TaskLogWriter logWriter,
                                ApplicationContext context,
                                RepoProviderRegistry repoProviders) {
        this(projectRepository, gitService, autoBranchRepository, policyService, taskRepository,
                lockRepository, branchCache, props, logWriter, context, repoProviders, null);
    }

    @Autowired
    public BranchCleanupService(ProjectRepository projectRepository, GitService gitService,
                                AutoBranchRepository autoBranchRepository,
                                BranchCleanupPolicyService policyService,
                                MergeTaskRepository taskRepository,
                                ProjectLockRepository lockRepository,
                                BranchCacheService branchCache,
                                AppProperties props,
                                TaskLogWriter logWriter,
                                ApplicationContext context,
                                RepoProviderRegistry repoProviders,
                                OwnerService ownerService) {
        this.projectRepository = projectRepository;
        this.gitService = gitService;
        this.autoBranchRepository = autoBranchRepository;
        this.policyService = policyService;
        this.taskRepository = taskRepository;
        this.lockRepository = lockRepository;
        this.branchCache = branchCache;
        this.props = props;
        this.logWriter = logWriter;
        this.context = context;
        this.repoProviders = repoProviders;
        this.ownerService = ownerService;
    }

    private RepoProvider provider(Project project) {
        return repoProviders == null ? null : repoProviders.forProject(project);
    }

    /** 只读预览：不获取系统锁、不删除 Git/DB 数据。 */
    public CleanupRunResult dryRun(Long projectId, String triggerEvent) {
        Project project = requireActiveProject(projectId);
        String event = normalizeEvent(triggerEvent, "MANUAL");
        EffectivePolicy policy = policyService.resolve(project);
        return evaluate(project, policy, event, null, null, true).result();
    }

    /** 手动入口：dryRun 不加锁；实际执行获取 task_id=null/acquired_by=0 的系统锁，失败 409。 */
    public CleanupRunResult runManual(Long projectId, boolean dryRun, String triggerEvent) {
        return run(projectId, dryRun, triggerEvent);
    }

    /** 兼容入口；triggerEvent 为空时默认 MANUAL。 */
    public CleanupRunResult run(Long projectId, boolean dryRun, String triggerEvent) {
        Project project = requireActiveProject(projectId);
        String event = normalizeEvent(triggerEvent, "MANUAL");
        EffectivePolicy policy = policyService.resolve(project);
        if (dryRun) {
            return evaluate(project, policy, event, null, null, true).result();
        }
        if (!policy.enabled()) {
            throw ApiException.badRequest("清理策略已禁用，无法执行清理");
        }
        ProjectLock owned = acquireSystemLock(projectId);
        try {
            Evaluation evaluation = evaluate(project, policy, event, null, null, false);
            return execute(project, event, evaluation, null);
        } finally {
            releaseSystemLock(projectId, owned);
        }
    }

    /**
     * 任务钩子入口（仅 TRIGGER）：复用任务已有项目锁、不重复加锁；
     * 策略未命中/忙碌/任何异常均吞掉，绝不改变任务终态。
     */
    public CleanupRunResult runForEvent(Project project, String event, MergeTask task) {
        String eventName = safeEvent(event);
        ProjectLock ownedSystemLock = null;
        try {
            if (project == null || project.getDeletedAt() != null || project.getId() == null) {
                return CleanupRunResult.empty(eventName, false);
            }
            if (task != null) {
                if (task.getProjectId() != null && !Objects.equals(task.getProjectId(), project.getId())) {
                    return CleanupRunResult.empty(eventName, false);
                }
                if (!"TRIGGER".equals(task.getTaskType())) {
                    return CleanupRunResult.empty(eventName, false);
                }
            }
            CleanupTriggerEvent parsed = CleanupTriggerEvent.parse(eventName);
            EffectivePolicy policy = policyService.resolve(project);
            if (!policy.enabled() || !policy.triggerEvents().contains(parsed)) {
                return CleanupRunResult.empty(eventName, false);
            }
            // 任务钩子：任务仍持锁时复用任务锁；任务锁已释放（任务结束后清理）时改取系统锁，
            // 保证与可能刚启动的新任务互斥；已有其他持有者则跳过本次清理。
            Optional<ProjectLock> existing = lockRepository.findById(project.getId());
            if (existing.isPresent()) {
                boolean sameTask = task != null && existing.get().getTaskId() != null
                        && existing.get().getTaskId().equals(task.getId());
                if (!sameTask) {
                    log.debug("清理跳过（项目忙碌）: project={}, event={}", project.getId(), eventName);
                    return CleanupRunResult.empty(eventName, false);
                }
            } else {
                ownedSystemLock = acquireSystemLock(project.getId());
            }
            Evaluation evaluation = evaluate(project, policy, eventName,
                    task == null ? null : task.getAutoBranch(),
                    task == null ? null : task.getId(), false);
            return execute(project, eventName, evaluation, task);
        } catch (Exception e) {
            log.warn("任务钩子清理失败（已忽略）: project={}, event={}, reason={}",
                    project == null ? null : project.getId(), eventName, safeMessage(e.getMessage()));
            return CleanupRunResult.empty(eventName, false);
        } finally {
            if (ownedSystemLock != null) {
                releaseSystemLock(project.getId(), ownedSystemLock);
            }
        }
    }

    /** 多事件去重入口：按顺序找到首个命中的事件并执行一次（DEPLOY_AFTER/TASK_SUCCESS 同时命中仅执行一次）。 */
    public CleanupRunResult runWithTaskLock(Project project, MergeTask task, String... events) {
        if (events == null || events.length == 0) {
            return CleanupRunResult.empty("MANUAL", false);
        }
        for (String event : events) {
            if (event == null || event.isBlank()) {
                continue;
            }
            CleanupRunResult result = runForEvent(project, event, task);
            if (result.scanned() > 0 || !result.deleted().isEmpty() || !result.failed().isEmpty()) {
                return result;
            }
        }
        return CleanupRunResult.empty(safeEvent(events[0]), false);
    }

    /** 计算候选（纯只读），供测试与外部预览复用。 */
    public Evaluation evaluate(Project project, EffectivePolicy policy, String event,
                               String currentAutoBranch, Long excludeTaskId, boolean dryRun) {
        ZoneId zone = zone();
        LocalDateTime now = LocalDateTime.now(zone);
        RepoProvider provider = provider(project);
        List<BranchRef> refs = provider != null
                ? provider.listTargetRefs(project, dryRun)
                : (dryRun ? gitService.listAllRefsReadOnly(project) : gitService.listAllRefs(project));
        Map<String, AutoBranch> records = indexRecords(project.getId());
        Map<String, String> protectedBranches = protectedReasons(project, currentAutoBranch, excludeTaskId);

        List<CandidateState> states = new ArrayList<>();
        for (BranchRef ref : refs) {
            String name = ref.name();
            AutoBranch record = records.get(name);
            LocalDateTime commitTime = epochToTime(ref.commitEpoch(), zone);
            LocalDateTime basis = commitTime;
            String reason = null;

            String protectedReason = protectedBranches.get(name);
            if (protectedReason != null) {
                reason = protectedReason;
            } else if (!policy.matchesInclude(name)) {
                reason = "not-matched";
            } else if (policy.matchesExclude(name)) {
                reason = "excluded-regex";
            } else {
                reason = resolveExpiry(policy, record, commitTime, now);
                basis = basisTime(policy, record, commitTime);
            }
            long ageDays = basis == null ? 0 : Math.max(0, Duration.between(basis, now).toDays());
            states.add(new CandidateState(name, format(commitTime),
                    format(record == null ? null : record.getLastUsedAt()),
                    format(record == null ? null : record.getCreatedAt()),
                    ageDays, "expired".equals(reason),
                    "expired".equals(reason) ? "DELETE" : "SKIP",
                    reason == null ? "not-expired" : reason,
                    basis, commitTime, record));
        }

        if (policy.keepLatestCount() > 0) {
            List<CandidateState> expired = states.stream()
                    .filter(s -> "expired".equals(s.reason()))
                    .sorted(Comparator.comparing(CandidateState::recency,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .toList();
            int keep = Math.min(policy.keepLatestCount(), expired.size());
            for (int i = 0; i < keep; i++) {
                CandidateState state = expired.get(i);
                int index = indexOfBranch(states, state.branch());
                if (index >= 0) {
                    states.set(index, new CandidateState(state.branch(), state.commitTime(),
                            state.lastUsedAt(), state.createdAt(), state.ageDays(), false, "SKIP",
                            "keep-latest", state.basis(), state.commit(), state.record()));
                }
            }
        }

        List<CleanupRunResult.Candidate> candidates = new ArrayList<>();
        List<CleanupRunResult.SkippedBranch> skipped = new ArrayList<>();
        List<String> eligible = new ArrayList<>();
        for (CandidateState state : states) {
            candidates.add(new CleanupRunResult.Candidate(state.branch(), state.commitTime(),
                    state.lastUsedAt(), state.createdAt(), state.ageDays(),
                    state.eligible(), state.action(), state.reason()));
            if (state.eligible()) {
                eligible.add(state.branch());
            } else {
                skipped.add(new CleanupRunResult.SkippedBranch(state.branch(), state.reason()));
            }
        }
        CleanupRunResult result = new CleanupRunResult(dryRun, event, refs.size(),
                List.copyOf(candidates), List.of(), List.copyOf(skipped), List.of());
        return new Evaluation(result, records, eligible);
    }

    /** 计算结果的内部载体：预览结果 + 记录索引 + 待删除分支。 */
    public record Evaluation(CleanupRunResult result, Map<String, AutoBranch> records,
                             List<String> eligibleBranches) {
    }

    private record CandidateState(String branch, String commitTime, String lastUsedAt, String createdAt,
                                  long ageDays, boolean eligible, String action, String reason,
                                  LocalDateTime basis, LocalDateTime commit, AutoBranch record) {

        LocalDateTime recency() {
            if (record != null && record.getLastUsedAt() != null) {
                return record.getLastUsedAt();
            }
            return commit;
        }
    }

    private CleanupRunResult execute(Project project, String event, Evaluation evaluation, MergeTask task) {
        List<CleanupRunResult.DeletedBranch> deleted = new ArrayList<>();
        List<CleanupRunResult.DeletedBranch> failed = new ArrayList<>();
        RepoProvider provider = provider(project);
        for (String branch : evaluation.eligibleBranches()) {
            try {
                if (provider != null) {
                    provider.deleteTarget(project, branch);
                } else if (gitService.isRemote(project)) {
                    gitService.deleteRemoteBranch(project, branch);
                } else {
                    gitService.deleteLocalBranch(project, branch);
                }
                AutoBranch record = evaluation.records().get(branch);
                if (record != null) {
                    record.setDeleted(true);
                    autoBranchRepository.save(record);
                }
                deleted.add(new CleanupRunResult.DeletedBranch(branch, "已删除"));
                log.info("清理分支成功: project={}, branch={}, event={}", project.getId(), branch, event);
            } catch (Exception e) {
                String message = safeMessage(e.getMessage());
                failed.add(new CleanupRunResult.DeletedBranch(branch, message));
                log.warn("清理分支失败: project={}, branch={}, reason={}", project.getId(), branch, message);
            }
        }
        if (!deleted.isEmpty() && branchCache != null) {
            branchCache.invalidate(project.getId());
        }
        CleanupRunResult preview = evaluation.result();
        CleanupRunResult result = new CleanupRunResult(false, event, preview.scanned(),
                preview.candidates(), List.copyOf(deleted), preview.skipped(), List.copyOf(failed));
        if (!deleted.isEmpty() || !failed.isEmpty()) {
            log.info("清理完成: project={}, event={}, deleted={}, failed={}",
                    project.getId(), event, deleted.size(), failed.size());
            CleanupAuditBridge.record(context, "CLEANUP", "BRANCH", String.valueOf(project.getId()),
                    "清理执行: event=" + event + ", deleted=" + deleted.size()
                            + ", failed=" + failed.size() + ", branches="
                            + branchSummary(deleted, failed));
        }
        if (task != null && logWriter != null) {
            logWriter.log(task.getId(), null, "CLEANUP", failed.isEmpty() ? "INFO" : "WARN",
                    "自动分支清理: event=" + event + ", 删除 " + deleted.size()
                            + " 个, 失败 " + failed.size() + " 个");
        }
        return result;
    }

    private static String branchSummary(List<CleanupRunResult.DeletedBranch> deleted,
                                        List<CleanupRunResult.DeletedBranch> failed) {
        List<String> names = new ArrayList<>();
        for (CleanupRunResult.DeletedBranch item : deleted) {
            names.add(item.branch());
        }
        for (CleanupRunResult.DeletedBranch item : failed) {
            names.add(item.branch() + "(failed)");
        }
        String joined = String.join(",", names);
        return joined.length() > 1000 ? joined.substring(0, 1000) : joined;
    }

    private Map<String, AutoBranch> indexRecords(Long projectId) {
        Map<String, AutoBranch> map = new LinkedHashMap<>();
        if (projectId == null) {
            return map;
        }
        for (AutoBranch record : autoBranchRepository.findByProjectId(projectId)) {
            if (record == null || record.getBranchName() == null) {
                continue;
            }
            AutoBranch existing = map.get(record.getBranchName());
            if (existing == null || Boolean.TRUE.equals(existing.getDeleted())
                    && !Boolean.TRUE.equals(record.getDeleted())) {
                map.put(record.getBranchName(), record);
            }
        }
        return map;
    }

    private Map<String, String> protectedReasons(Project project, String currentAutoBranch,
                                                 Long excludeTaskId) {
        Map<String, String> protectedMap = new LinkedHashMap<>();
        putIfPresent(protectedMap, project.getBaseBranch(), "protected-base");
        putIfPresent(protectedMap, currentAutoBranch, "protected-current");
        RepoProvider provider = provider(project);
        String head = provider != null ? provider.currentHeadBranch(project)
                : gitService.currentHeadBranch(project);
        putIfPresent(protectedMap, head, "protected-head");
        if (excludeTaskId != null) {
            taskRepository.findById(excludeTaskId)
                    .map(MergeTask::getAutoBranch)
                    .ifPresent(branch -> putIfPresent(protectedMap, branch, "protected-current"));
        }
        for (MergeTask task : taskRepository.findByStatusIn(CleanupStatuses.NON_TERMINAL)) {
            if (project.getId() != null && Objects.equals(task.getProjectId(), project.getId())) {
                putIfPresent(protectedMap, task.getAutoBranch(), "protected-running-task");
            }
        }
        return protectedMap;
    }

    private static int indexOfBranch(List<CandidateState> states, String branch) {
        for (int i = 0; i < states.size(); i++) {
            if (states.get(i).branch().equals(branch)) {
                return i;
            }
        }
        return -1;
    }

    private static void putIfPresent(Map<String, String> target, String branch, String reason) {
        if (branch != null && !branch.isBlank()) {
            target.putIfAbsent(branch.trim(), reason);
        }
    }

    private String resolveExpiry(EffectivePolicy policy, AutoBranch record,
                                 LocalDateTime commitTime, LocalDateTime now) {
        LocalDateTime basis = basisTime(policy, record, commitTime);
        if (basis == null) {
            return "missing-record";
        }
        return Duration.between(basis, now).toDays() > policy.retentionDays() ? "expired" : "not-expired";
    }

    private static LocalDateTime basisTime(EffectivePolicy policy, AutoBranch record,
                                           LocalDateTime commitTime) {
        return switch (policy.timeBasis()) {
            case LAST_COMMIT -> commitTime;
            case LAST_USED -> record == null ? null : record.getLastUsedAt();
            case CREATED_AT -> record == null ? null : record.getCreatedAt();
            case LAST_COMMIT_OR_LAST_USED -> {
                // 最后提交时间与合并/使用记录（lastUsedAt，缺省合并记录创建时间）取较晚者；
                // 没有 auto_branch 记录时按提交时间判定（无记录分支也可按 30 天无提交清理）
                if (record == null) {
                    yield commitTime;
                }
                LocalDateTime used = record.getLastUsedAt() != null
                        ? record.getLastUsedAt() : record.getCreatedAt();
                if (used == null) {
                    yield commitTime;
                }
                if (commitTime == null) {
                    yield used;
                }
                yield used.isAfter(commitTime) ? used : commitTime;
            }
        };
    }

    private ProjectLock acquireSystemLock(Long projectId) {
        if (lockRepository.findById(projectId).isPresent()) {
            throw ApiException.conflict("PROJECT_BUSY", "项目忙碌，无法执行清理", null);
        }
        ProjectLock lock = new ProjectLock();
        lock.setProjectId(projectId);
        lock.setTaskId(null);
        lock.setAcquiredBy(0L);
        lock.setAcquiredAt(LocalDateTime.now());
        try {
            ProjectLock saved = lockRepository.saveAndFlush(lock);
            return saved == null ? lock : saved;
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("PROJECT_BUSY", "项目忙碌，无法执行清理", null);
        }
    }

    private void releaseSystemLock(Long projectId, ProjectLock owned) {
        try {
            lockRepository.findById(projectId).ifPresent(current -> {
                // 系统锁（task_id=null）由本调用方持有；不能依赖 LocalDateTime 纳秒/微秒精度相等比较
                if (current.getTaskId() == null) {
                    lockRepository.delete(current);
                }
            });
        } catch (Exception e) {
            log.warn("释放清理系统锁失败: project={}", projectId, e);
        }
    }

    private boolean canRunWithLock(Long projectId, MergeTask task) {
        Optional<ProjectLock> existing = lockRepository.findById(projectId);
        if (existing.isEmpty()) {
            return true;
        }
        if (task == null) {
            return false;
        }
        Long holderTaskId = existing.get().getTaskId();
        return holderTaskId != null && holderTaskId.equals(task.getId());
    }

    private Project requireActiveProject(Long projectId) {
        if (projectId == null) {
            throw ApiException.badRequest("项目 ID 不能为空");
        }
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        if (project.getDeletedAt() != null) {
            throw ApiException.notFound("项目不存在或已删除");
        }
        if (ownerService != null && CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(project.getOwnerId())) {
            throw ApiException.forbidden("无权限操作该项目清理");
        }
        return project;
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(props.getScheduler().getTimezone());
        } catch (Exception e) {
            return ZoneId.systemDefault();
        }
    }

    private static LocalDateTime epochToTime(long epoch, ZoneId zone) {
        return epoch > 0 ? LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), zone) : null;
    }

    private static String format(LocalDateTime time) {
        return time == null ? null : DISPLAY.format(time);
    }

    private static String normalizeEvent(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : CleanupTriggerEvent.parse(raw).name();
    }

    private static String safeEvent(String raw) {
        try {
            return CleanupTriggerEvent.parse(raw).name();
        } catch (Exception e) {
            return raw == null ? "MANUAL" : Masking.mask(raw);
        }
    }

    private static String safeMessage(String message) {
        String masked = Masking.mask(message == null ? "未知错误" : message);
        return masked.length() > 500 ? masked.substring(0, 500) : masked;
    }
}
