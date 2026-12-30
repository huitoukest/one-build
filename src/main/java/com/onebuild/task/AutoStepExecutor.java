package com.onebuild.task;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitErrorMapper;
import com.onebuild.git.GitResult;
import com.onebuild.project.Project;
import com.onebuild.repo.RepoCheckResult;
import com.onebuild.repo.RepoMergeOutcome;
import com.onebuild.repo.RepoProvider;
import com.onebuild.repo.RepoProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 内置自动步骤执行器：AUTO1 检查/拉取、AUTO2 本地合并+准备、AUTO3 远端推送。 */
@Service
public class AutoStepExecutor {

    private static final Logger log = LoggerFactory.getLogger(AutoStepExecutor.class);

    private final RepoProviderRegistry repoProviders;
    private final TaskStepRepository taskStepRepository;
    private final TaskLogWriter logWriter;
    private final AppProperties props;
    private final MergeTaskRepository taskRepository;
    private final com.onebuild.git.AutoBranchRepository autoBranchRepository;
    private final TaskStateGuard stateGuard;

    public AutoStepExecutor(RepoProviderRegistry repoProviders,
                            TaskStepRepository taskStepRepository, TaskLogWriter logWriter,
                            AppProperties props, MergeTaskRepository taskRepository,
                            com.onebuild.git.AutoBranchRepository autoBranchRepository,
                            TaskStateGuard stateGuard) {
        this.repoProviders = repoProviders;
        this.taskStepRepository = taskStepRepository;
        this.logWriter = logWriter;
        this.props = props;
        this.taskRepository = taskRepository;
        this.autoBranchRepository = autoBranchRepository;
        this.stateGuard = stateGuard;
    }

    /** AUTO 步骤执行结果；status ∈ SUCCESS/FAILED/CONFLICT/TIMEOUT/CANCELLED。 */
    public record AutoStepOutcome(String status, String failedStage, String message, String excerpt,
                                  Path workspace, String autoBranch, String baseCommitSha,
                                  String autoCommitSha) {
        public static AutoStepOutcome success(String excerpt, Path workspace, String autoBranch,
                                              String baseSha, String autoSha) {
            return new AutoStepOutcome(TaskEnums.StepStatus.SUCCESS.name(), null, null,
                    excerpt, workspace, autoBranch, baseSha, autoSha);
        }
    }

    /**
     * 执行内置自动步骤并回写 task_step / task_log。
     *
     * @param emptySources 来源分支是否为空
     * @param trigger 是否 TRIGGER 任务（MERGE 任务 AUTO2 不做工作空间准备）
     */
    public AutoStepOutcome run(String builtinKey, MergeTask task, Project project, TaskStep taskStep,
                               int stepIndex, boolean emptySources, boolean trigger,
                               BooleanSupplier cancelCheck, long deadlineMillis) {
        long started = System.currentTimeMillis();
        try {
            if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                return abort(task, taskStep, stepIndex, cancelCheck, deadlineMillis);
            }
            AutoStepOutcome outcome = switch (builtinKey) {
                case com.onebuild.trigger.BuiltinStepKeys.AUTO_CHECK_OR_PULL ->
                        runCheckOrPull(task, project, taskStep, stepIndex, cancelCheck, deadlineMillis);
                case com.onebuild.trigger.BuiltinStepKeys.AUTO_MERGE_LOCAL ->
                        runMergeLocal(task, project, taskStep, stepIndex, emptySources, trigger,
                                cancelCheck, deadlineMillis);
                case com.onebuild.trigger.BuiltinStepKeys.AUTO_PUSH_REMOTE ->
                        runPushRemote(task, project, taskStep, stepIndex, cancelCheck, deadlineMillis);
                default -> new AutoStepOutcome(TaskEnums.StepStatus.FAILED.name(), null,
                        "未知内置步骤: " + builtinKey, null, null, null, null, null);
            };
            // 步骤内（git/svn/准备）耗尽整体预算或被取消：写当前自动步骤对应的阶段，不用下一步阶段
            if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                boolean cancelled = cancelCheck != null && cancelCheck.getAsBoolean();
                String stage = switch (builtinKey) {
                    case com.onebuild.trigger.BuiltinStepKeys.AUTO_MERGE_LOCAL -> trigger
                            ? TaskEnums.TaskStage.PREPARE.name() : TaskEnums.TaskStage.MERGE.name();
                    case com.onebuild.trigger.BuiltinStepKeys.AUTO_PUSH_REMOTE ->
                            TaskEnums.TaskStage.PUSH.name();
                    default -> TaskEnums.TaskStage.PREPARE.name();
                };
                outcome = cancelled
                        ? new AutoStepOutcome(TaskEnums.StepStatus.CANCELLED.name(), null,
                                "任务已取消", outcome.excerpt(), outcome.workspace(), outcome.autoBranch(),
                                outcome.baseCommitSha(), outcome.autoCommitSha())
                        : new AutoStepOutcome(TaskEnums.StepStatus.TIMEOUT.name(), stage,
                                "整体超时", outcome.excerpt(), outcome.workspace(), outcome.autoBranch(),
                                outcome.baseCommitSha(), outcome.autoCommitSha());
            }
            finish(taskStep, outcome, started);
            return outcome;
        } catch (ApiException e) {
            return fail(task, taskStep, stepIndex, "PREPARE", e.getMessage(), started);
        } catch (RuntimeException e) {
            log.error("自动步骤 {} 执行异常 task={}", builtinKey, task.getId(), e);
            return fail(task, taskStep, stepIndex, "PREPARE",
                    "自动步骤异常: " + Masking.mask(String.valueOf(e.getMessage())), started);
        }
    }

    private AutoStepOutcome runCheckOrPull(MergeTask task, Project project, TaskStep taskStep,
                                           int stepIndex, BooleanSupplier cancelCheck, long deadlineMillis) {
        RepoProvider provider = repoProviders.forProject(project);
        task.setStatus(TaskEnums.TaskStatus.PREPARING.name());
        task.setStage(TaskEnums.TaskStage.PREPARE.name());
        saveTask(task);
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO",
                provider.isSvn() ? "检查 SVN 仓库/基准路径/修订" : "检查工作空间/拉取最新数据");
        RepoCheckResult result = provider.checkOrPull(project, task.getId(), cancelCheck, deadlineMillis);
        String excerpt = result.excerpt() == null ? "" : result.excerpt();
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO", excerpt);
        return AutoStepOutcome.success(excerpt, result.workspace(), null, null, null);
    }

    private AutoStepOutcome runMergeLocal(MergeTask task, Project project, TaskStep taskStep,
                                          int stepIndex, boolean emptySources, boolean trigger,
                                          BooleanSupplier cancelCheck, long deadlineMillis) {
        RepoProvider provider = repoProviders.forProject(project);
        List<String> sources = task.getSourceBranches() == null || task.getSourceBranches().isBlank()
                ? List.of() : new ArrayList<>(List.of(task.getSourceBranches().split(",")));
        String target = task.getAutoBranch();
        if (emptySources) {
            task.setMergeFinishedAt(LocalDateTime.now());
            if (provider.isSvn()) {
                try {
                    Long rev = provider.resolveRevision(project, target);
                    task.setBaseRevision(rev);
                    task.setTargetRevision(rev);
                    if (rev != null) {
                        task.setBaseCommitSha(String.valueOf(rev));
                        task.setAutoCommitSha(String.valueOf(rev));
                    }
                } catch (Exception e) {
                    log.debug("解析 SVN 空来源基准修订失败: task={}", task.getId());
                }
            }
            logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO",
                    provider.isSvn() ? "无来源路径，使用基准路径 " + project.getBaseBranch()
                            : "无来源分支，使用基分支 " + project.getBaseBranch());
        } else {
            task.setStatus(TaskEnums.TaskStatus.MERGING.name());
            task.setStage(TaskEnums.TaskStage.MERGE.name());
            if (task.getStartedAt() == null) {
                task.setStartedAt(LocalDateTime.now());
            }
            saveTask(task);
            logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO",
                    (provider.isSvn() ? "开始合并 " : "开始合并 ") + project.getBaseBranch() + " + "
                            + task.getSourceBranches());
            RepoMergeOutcome outcome = provider.mergeLocal(task, project, sources, target,
                    cancelCheck, deadlineMillis);
            task.setMergeFinishedAt(LocalDateTime.now());
            logWriter.log(task.getId(), stepIndex, taskStep.getName(),
                    outcome.success() ? "INFO" : "ERROR", outcome.log());
            if (!outcome.success()) {
                boolean conflict = outcome.outcome() == RepoMergeOutcome.Outcome.CONFLICT;
                String stage = TaskEnums.TaskStage.MERGE.name();
                String message;
                if (conflict) {
                    String files = outcome.conflictFiles() == null || outcome.conflictFiles().isEmpty()
                            ? "" : " 文件: " + String.join(", ", outcome.conflictFiles());
                    message = "合并冲突: " + (provider.isSvn() ? "冲突来源路径 " : "冲突分支 ")
                            + outcome.conflictBranch() + files;
                    if (outcome.autoBranch() != null) {
                        task.setAutoBranch(outcome.autoBranch());
                    }
                    task.setConflictBranch(outcome.conflictBranch());
                    task.setConflictSource(outcome.conflictBranch());
                    task.setConflictFiles(outcome.conflictFiles() == null
                            ? null : String.join(", ", outcome.conflictFiles()));
                    applyOutcomeRevisions(task, outcome, provider.isSvn());
                    saveTask(task);
                    upsertAutoBranch(task, project, emptySources);
                } else {
                    boolean commitFailure = provider.isSvn() && isCommitFailure(outcome.log());
                    stage = commitFailure ? TaskEnums.TaskStage.PUSH.name() : TaskEnums.TaskStage.MERGE.name();
                    message = Masking.mask(outcome.log() == null ? "合并失败" : tail(outcome.log()));
                    applyOutcomeRevisions(task, outcome, provider.isSvn());
                    if (task.getAutoBranch() == null && outcome.autoBranch() != null) {
                        task.setAutoBranch(outcome.autoBranch());
                    }
                    saveTask(task);
                }
                return new AutoStepOutcome(
                        conflict ? TaskEnums.TaskStatus.CONFLICT.name()
                                : TaskEnums.StepStatus.FAILED.name(),
                        stage, message, outcome.log(), null,
                        outcome.autoBranch() == null ? target : outcome.autoBranch(),
                        outcome.baseCommitSha(), outcome.autoCommitSha());
            }
            if (outcome.autoBranch() != null) {
                task.setAutoBranch(outcome.autoBranch());
            }
            applyOutcomeRevisions(task, outcome, provider.isSvn());
            saveTask(task);
            upsertAutoBranch(task, project, emptySources);
        }
        Path workspace = null;
        if (trigger) {
            task.setStatus(TaskEnums.TaskStatus.PREPARING.name());
            task.setStage(TaskEnums.TaskStage.PREPARE.name());
            saveTask(task);
            try {
                workspace = provider.prepareWorkspace(project, task, target,
                        task.getTargetRevision(), task.getId(), cancelCheck, deadlineMillis);
                logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO",
                        "工作空间就绪: " + workspace);
            } catch (ApiException e) {
                if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
                    return new AutoStepOutcome(TaskEnums.StepStatus.FAILED.name(),
                            TaskEnums.TaskStage.PREPARE.name(), e.getMessage(), null, null,
                            target, null, null);
                }
                return new AutoStepOutcome(TaskEnums.StepStatus.FAILED.name(),
                        TaskEnums.TaskStage.PREPARE.name(), e.getMessage(), null, null,
                        target, null, null);
            }
        }
        String excerpt = (emptySources
                ? (provider.isSvn() ? "无来源，基准路径 " + project.getBaseBranch()
                : "无来源，基准 " + project.getBaseBranch())
                : "合并完成") + (workspace == null ? "" : "；工作空间: " + workspace);
        return AutoStepOutcome.success(excerpt, workspace, target,
                task.getBaseCommitSha(), task.getAutoCommitSha());
    }

    private void applyOutcomeRevisions(MergeTask task, RepoMergeOutcome outcome, boolean svn) {
        if (outcome.baseCommitSha() != null) {
            task.setBaseCommitSha(outcome.baseCommitSha());
        }
        if (outcome.autoCommitSha() != null) {
            task.setAutoCommitSha(outcome.autoCommitSha());
        }
        if (outcome.baseRevision() != null) {
            task.setBaseRevision(outcome.baseRevision());
            if (svn) {
                task.setBaseCommitSha(String.valueOf(outcome.baseRevision()));
            }
        }
        if (outcome.targetRevision() != null) {
            task.setTargetRevision(outcome.targetRevision());
            if (svn) {
                task.setAutoCommitSha(String.valueOf(outcome.targetRevision()));
            }
        }
    }

    private boolean isCommitFailure(String log) {
        return log != null && (log.contains("提交失败") || log.contains("提交目标路径失败")
                || log.contains("提交被拒绝"));
    }

    private AutoStepOutcome runPushRemote(MergeTask task, Project project, TaskStep taskStep,
                                          int stepIndex, BooleanSupplier cancelCheck, long deadlineMillis) {
        RepoProvider provider = repoProviders.forProject(project);
        task.setStatus(TaskEnums.TaskStatus.PUSHING.name());
        task.setStage(TaskEnums.TaskStage.PUSH.name());
        saveTask(task);
        String target = task.getAutoBranch();
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO",
                "推送目标分支到远端: " + target);
        GitResult result = provider.pushRemote(task.getId(), project, target, cancelCheck, deadlineMillis);
        if (!result.ok()) {
            return new AutoStepOutcome(TaskEnums.StepStatus.FAILED.name(),
                    TaskEnums.TaskStage.PUSH.name(), "推送失败: " + GitErrorMapper.trim(result.output()),
                    result.output(), null, target, null, null);
        }
        String excerpt = com.onebuild.git.MergeService.isPushSkipped(result)
                ? firstNonBlankLine(result.output())
                : "已推送目标分支: " + target;
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "INFO", excerpt);
        return AutoStepOutcome.success(excerpt, null, target, null, null);
    }

    private AutoStepOutcome abort(MergeTask task, TaskStep taskStep, int stepIndex,
                                  BooleanSupplier cancelCheck, long deadlineMillis) {
        boolean cancelled = cancelCheck != null && cancelCheck.getAsBoolean();
        String status = cancelled ? TaskEnums.StepStatus.CANCELLED.name()
                : TaskEnums.StepStatus.TIMEOUT.name();
        return new AutoStepOutcome(status, null, cancelled ? "任务已取消" : "整体超时",
                null, null, null, null, null);
    }

    private AutoStepOutcome fail(MergeTask task, TaskStep taskStep, int stepIndex, String failedStage,
                                 String message, long started) {
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "ERROR", message);
        return new AutoStepOutcome(TaskEnums.StepStatus.FAILED.name(), failedStage, message,
                message, null, null, null, null);
    }

    private void finish(TaskStep taskStep, AutoStepOutcome outcome, long started) {
        boolean success = TaskEnums.StepStatus.SUCCESS.name().equals(outcome.status());
        // 冲突是任务终态（CONFLICT），但 task_step.step_status 无 CONFLICT 值，按规格仍记 FAILED
        boolean conflict = TaskEnums.TaskStatus.CONFLICT.name().equals(outcome.status());
        taskStep.setStatus(conflict ? TaskEnums.StepStatus.FAILED.name() : outcome.status());
        taskStep.setResultCode(success ? 0 : null);
        taskStep.setExitCode(success ? 0 : null);
        taskStep.setAttempts(1);
        taskStep.setLastBodyExcerpt(truncate(outcome.excerpt()));
        taskStep.setFinishedAt(LocalDateTime.now());
        taskStep.setLogSize(logWriter.size(taskStep.getTaskId(), stepIndexOf(taskStep)));
        taskStepRepository.save(taskStep);
    }

    private int stepIndexOf(TaskStep taskStep) {
        return taskStep.getStepIndex() == null ? -1 : taskStep.getStepIndex();
    }

    private void upsertAutoBranch(MergeTask task, Project project, boolean emptySources) {
        com.onebuild.git.AutoBranchRepository repo = autoBranchRepository;
        if (repo == null || emptySources || task.getAutoBranch() == null
                || task.getAutoBranch().equals(task.getBaseBranch())) {
            return;
        }
        com.onebuild.git.AutoBranch branch = repo
                .findByProjectIdAndBranchName(task.getProjectId(), task.getAutoBranch())
                .orElseGet(com.onebuild.git.AutoBranch::new);
        branch.setProjectId(task.getProjectId());
        branch.setBranchName(task.getAutoBranch());
        branch.setBaseBranch(task.getBaseBranch());
        branch.setSourceBranches(task.getSourceBranches());
        int idx = task.getAutoBranch().lastIndexOf('_');
        branch.setSuffix(idx >= 0 ? task.getAutoBranch().substring(idx + 1) : "");
        branch.setLastCommitAt(LocalDateTime.now());
        branch.setLastUsedAt(LocalDateTime.now());
        branch.setDeleted(false);
        if (branch.getCreatedAt() == null) {
            branch.setCreatedAt(LocalDateTime.now());
        }
        repo.save(branch);
    }

    private void saveTask(MergeTask task) {
        stateGuard.saveUnlessForced(task);
    }

    private String firstNonBlankLine(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                return line.strip();
            }
        }
        return "";
    }

    private String tail(String text) {
        if (text == null) {
            return "";
        }
        String t = text.strip();
        return t.length() > 1000 ? t.substring(t.length() - 1000) : t;
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        int max = Math.max(2000, props.getStep().getExcerptMaxChars());
        return text.length() > max ? text.substring(text.length() - max) : text;
    }
}
