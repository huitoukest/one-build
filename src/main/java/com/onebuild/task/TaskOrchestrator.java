package com.onebuild.task;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.cleanup.BranchCleanupService;
import com.onebuild.common.Masking;
import com.onebuild.common.PathGuard;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.EnvAssembler;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.environment.PersonalEnvService;
import com.onebuild.exec.ScriptExecutor;
import com.onebuild.exec.StepExpressionEvaluator;
import com.onebuild.exec.StepExpressionRoot;
import com.onebuild.exec.StepResultView;
import com.onebuild.exec.TaskExpressionView;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.BranchCacheService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.trigger.BuiltinStepKeys;
import com.onebuild.trigger.StepCatalogService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.verify.HttpProbeClient;
import com.onebuild.verify.ProbeAttempt;
import com.onebuild.verify.VerificationConfig;
import com.onebuild.verify.VerificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 统一执行管线：类型 1 预处理 → 类型 2 内置 AUTO1→AUTO2→AUTO3 → 类型 3 自定义 → 类型 4 结束前。
 *
 * <p>所有步骤统一 0 基执行序号、task_step/task_log、计数、前序变量；SCRIPT 无轮询（非 0 立即失败）；
 * 任一步失败/超时/取消/冲突后剩余步骤 SKIPPED。MERGE 纯合并任务走 AUTO 管线（不准备、不执行用户步骤）。</p>
 */
@Service
public class TaskOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(TaskOrchestrator.class);

    private final MergeTaskRepository taskRepository;
    private final TaskStepRepository taskStepRepository;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final TriggerConfigRepository configRepository;
    private final StepCatalogService stepCatalogService;
    private final AutoStepExecutor autoStepExecutor;
    private final com.onebuild.git.GitService gitService;
    private final ScriptExecutor scriptExecutor;
    private final StepExpressionEvaluator expressionEvaluator;
    private final EnvAssembler envAssembler;
    private final PersonalEnvService personalEnvService;
    private final TaskRuntime runtime;
    private final TaskLogWriter logWriter;
    private final ProjectLockService lockService;
    private final VerificationService verificationService;
    private final HttpProbeClient probeClient;
    private final BranchCleanupService cleanupService;
    private final BranchCacheService branchCacheService;
    private final TaskStateGuard stateGuard;
    private final AppProperties props;
    private final ApplicationEventPublisher eventPublisher;

    public TaskOrchestrator(MergeTaskRepository taskRepository, TaskStepRepository taskStepRepository,
                            ProjectRepository projectRepository, EnvironmentRepository environmentRepository,
                            TriggerConfigRepository configRepository, StepCatalogService stepCatalogService,
                            AutoStepExecutor autoStepExecutor, com.onebuild.git.GitService gitService,
                            ScriptExecutor scriptExecutor,
                            StepExpressionEvaluator expressionEvaluator,
                            EnvAssembler envAssembler, PersonalEnvService personalEnvService, TaskRuntime runtime,
                            TaskLogWriter logWriter, ProjectLockService lockService,
                            VerificationService verificationService, HttpProbeClient probeClient,
                            BranchCleanupService cleanupService, BranchCacheService branchCacheService,
                            TaskStateGuard stateGuard, AppProperties props,
                            ApplicationEventPublisher eventPublisher) {
        this.taskRepository = taskRepository;
        this.taskStepRepository = taskStepRepository;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.configRepository = configRepository;
        this.stepCatalogService = stepCatalogService;
        this.autoStepExecutor = autoStepExecutor;
        this.gitService = gitService;
        this.scriptExecutor = scriptExecutor;
        this.expressionEvaluator = expressionEvaluator;
        this.envAssembler = envAssembler;
        this.personalEnvService = personalEnvService;
        this.runtime = runtime;
        this.logWriter = logWriter;
        this.lockService = lockService;
        this.verificationService = verificationService;
        this.probeClient = probeClient;
        this.cleanupService = cleanupService;
        this.branchCacheService = branchCacheService;
        this.stateGuard = stateGuard;
        this.props = props;
        this.eventPublisher = eventPublisher;
    }

    @Async("taskExecutor")
    public void runMergeAsync(Long taskId) {
        MergeTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        try {
            long deadline = overallDeadline(task);
            if (abortIfNeeded(task, deadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            Project project = loadProject(task);
            boolean emptySources = isEmptySources(task);
            List<StepCatalogService.PlannedStep> plans = mergePlans(project, !emptySources);
            runPlan(task, project, null, plans, deadline, false, emptySources);
        } catch (Exception e) {
            log.error("合并任务 {} 执行异常", taskId, e);
            fail(task, TaskEnums.TaskStage.MERGE.name(), null,
                    "执行异常: " + Masking.mask(e.getMessage()));
        } finally {
            release(task);
            publishTerminal(task);
            invalidateBranchCache(taskId);
            runtime.clear(taskId);
            logWriter.clear(taskId);
        }
    }

    @Async("taskExecutor")
    public void runTriggerAsync(Long taskId) {
        MergeTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        Project project = null;
        try {
            long deadline = overallDeadline(task);
            if (willTimeoutBeforeCancel(task, deadline)) {
                triggerCleanupBeforeTerminal(
                        projectRepository.findById(task.getProjectId()).orElse(null), task, false);
            }
            if (abortIfNeeded(task, deadline, TaskEnums.TaskStage.MERGE)) {
                return;
            }
            project = loadProject(task);
            TriggerConfig config = configRepository
                    .findByProjectIdAndEnvironmentIdAndDeleteBatchId(
                            task.getProjectId(), task.getEnvironmentId(), 0L)
                    .orElseThrow(() -> new IllegalStateException("触发配置不存在"));
            stepCatalogService.ensureBuiltins(config.getId());
            boolean emptySources = isEmptySources(task);
            List<StepCatalogService.PlannedStep> plans = stepCatalogService.resolvePlan(
                    config, project, !emptySources);
            // 部署前清理：任务持有项目锁，best-effort，绝不阻塞/改变部署流程
            try {
                cleanupService.runForEvent(project, "DEPLOY_BEFORE", task);
            } catch (Exception e) {
                log.warn("部署前清理钩子异常（已忽略）: task={}", taskId, e);
            }
            runPlan(task, project, config, plans, deadline, true, emptySources);
        } catch (Exception e) {
            log.error("触发任务 {} 执行异常", taskId, e);
            triggerCleanupBeforeTerminal(project, task, false);
            fail(task, task.getStage() == null ? TaskEnums.TaskStage.MERGE.name() : task.getStage(),
                    task.getStepCurrent(), "执行异常: " + Masking.mask(e.getMessage()));
        } finally {
            release(task);
            publishTerminal(task);
            invalidateBranchCache(taskId);
            runtime.clear(taskId);
            logWriter.clear(taskId);
        }
    }

    private void publishTerminal(MergeTask task) {
        if (eventPublisher == null || task == null || task.getId() == null || task.getProjectId() == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new TaskTerminalEvent(task.getId(), task.getProjectId()));
        } catch (Exception e) {
            log.warn("发布任务终态事件失败: task={}", task.getId(), e);
        }
    }

    /** 任务结束清理：在终态可见前、仍持有任务锁时 best-effort 执行，避免终态后锁占用窗口。 */
    private void triggerCleanupBeforeTerminal(Project project, MergeTask task, boolean success) {
        if (project == null || task == null || !"TRIGGER".equals(task.getTaskType())) {
            return;
        }
        try {
            if (success) {
                cleanupService.runWithTaskLock(project, task, "TASK_SUCCESS", "DEPLOY_AFTER");
            } else {
                cleanupService.runForEvent(project, "DEPLOY_AFTER", task);
            }
        } catch (Exception e) {
            log.warn("任务结束清理钩子异常（已忽略）: task={}", task.getId(), e);
        }
    }

    private void invalidateBranchCache(Long taskId) {
        try {
            if (branchCacheService == null || taskId == null) {
                return;
            }
            taskRepository.findById(taskId)
                    .map(MergeTask::getProjectId)
                    .ifPresent(branchCacheService::invalidate);
        } catch (Exception e) {
            log.debug("失效分支缓存失败（已忽略）: task={}", taskId);
        }
    }

    /** 统一计划循环。 */
    private void runPlan(MergeTask task, Project project, TriggerConfig config,
                         List<StepCatalogService.PlannedStep> plans, long deadline,
                         boolean trigger, boolean emptySources) {
        Long taskId = task.getId();
        if (task.getStartedAt() == null) {
            task.setStartedAt(LocalDateTime.now());
        }
        task.setStepTotal(plans.size());
        save(task);
        writePlanLevelLogs(task, project, plans, emptySources);

        List<TaskStep> taskSteps = new ArrayList<>();
        for (StepCatalogService.PlannedStep plan : plans) {
            TriggerStep step = plan.step();
            TaskStep taskStep = new TaskStep();
            taskStep.setTaskId(taskId);
            taskStep.setStepIndex(plan.executionIndex());
            taskStep.setConfigStepIndex(plan.configStepIndex());
            taskStep.setStepCategory(plan.stepCategory());
            taskStep.setBuiltinKey(plan.builtinKey());
            taskStep.setName(step.getName());
            taskStep.setStepType(isVerifyPlan(plan)
                    ? VerificationConfig.MODE_VERIFY_HTTP : step.getStepType());
            taskStep.setStatus(TaskEnums.StepStatus.PENDING.name());
            taskStep.setAttempts(0);
            taskStep.setLogSize(0L);
            taskSteps.add(taskStepRepository.save(taskStep));
        }

        Environment environment = task.getEnvironmentId() == null ? null
                : environmentRepository.findById(task.getEnvironmentId()).orElse(null);
        List<StepResultView> priorSteps = new ArrayList<>();
        Path workspace = null;
        BooleanSupplier cancelCheck = () -> runtime.isCancelled(taskId);

        for (StepCatalogService.PlannedStep plan : plans) {
            int i = plan.executionIndex();
            if (willTimeoutBeforeCancel(task, deadline)) {
                triggerCleanupBeforeTerminal(project, task, false);
            }
            if (abortIfNeeded(task, deadline, stageOf(plan))) {
                markRemaining(taskSteps, i, TaskEnums.StepStatus.SKIPPED.name());
                return;
            }
            TaskStep taskStep = taskSteps.get(i);
            setStage(task, plan);
            task.setStepCurrent(i + 1);
            taskStep.setStatus(TaskEnums.StepStatus.RUNNING.name());
            taskStep.setStartedAt(LocalDateTime.now());
            save(task);
            taskStepRepository.save(taskStep);

            StepOutcome outcome;
            if (plan.builtinKey() != null) {
                AutoStepExecutor.AutoStepOutcome auto = autoStepExecutor.run(plan.builtinKey(), task, project,
                        taskStep, i, emptySources, trigger, cancelCheck, deadline);
                if (auto.workspace() != null) {
                    workspace = auto.workspace();
                }
                outcome = mapAuto(auto.status());
                if (outcome == StepOutcome.SUCCESS) {
                    priorSteps.add(new StepResultView(i, taskStep.getName(),
                            TaskEnums.StepStatus.SUCCESS.name(), 0, auto.excerpt(),
                            taskStep.getStartedAt(), taskStep.getFinishedAt()));
                    continue;
                }
                markRemaining(taskSteps, i, TaskEnums.StepStatus.SKIPPED.name());
                if (trigger && outcome != StepOutcome.CANCELLED) {
                    triggerCleanupBeforeTerminal(project, task, false);
                }
                terminalFromAuto(task, outcome, auto, i);
                return;
            }
            Path root = plan.stepCategory() == TaskEnums.StepCategory.PRE.code()
                    ? initDir(task) : workspace;
            if (root == null) {
                root = gitServiceWorkspace(project);
            }
            boolean verifyPlan = isVerifyPlan(plan);
            outcome = verifyPlan
                    ? runVerificationStep(task, plan, taskStep, i, deadline)
                    : runScriptStep(task, project, environment, config, plan, taskStep, i,
                            root, priorSteps, cancelCheck, deadline);
            if (outcome == StepOutcome.SUCCESS) {
                priorSteps.add(new StepResultView(i, taskStep.getName(),
                        TaskEnums.StepStatus.SUCCESS.name(),
                        verifyPlan ? 0 : taskStep.getExitCode(),
                        taskStep.getLastBodyExcerpt(), taskStep.getStartedAt(), taskStep.getFinishedAt()));
                continue;
            }
            markRemaining(taskSteps, i, TaskEnums.StepStatus.SKIPPED.name());
            if (trigger && outcome != StepOutcome.CANCELLED) {
                triggerCleanupBeforeTerminal(project, task, false);
            }
            if (verifyPlan) {
                terminalFromVerify(task, outcome, taskStep, i);
            } else {
                terminalFromScript(task, outcome, plan, taskStep, i);
            }
            return;
        }

        triggerCleanupBeforeTerminal(project, task, true);
        release(task);
        task.setStatus((trigger ? TaskEnums.TaskStatus.SUCCESS : TaskEnums.TaskStatus.MERGED).name());
        task.setStage(null);
        task.setStepCurrent(plans.size());
        task.setMessage(trigger ? "全部步骤成功" : "合并成功");
        task.setFinishedAt(LocalDateTime.now());
        save(task);
    }

    private StepOutcome runScriptStep(MergeTask task, Project project, Environment environment,
                                      TriggerConfig config, StepCatalogService.PlannedStep plan,
                                      TaskStep taskStep, int stepIndex, Path root,
                                      List<StepResultView> priorSteps, BooleanSupplier cancelCheck,
                                      long deadlineMillis) {
        TriggerStep step = plan.step();
        if (TaskEnums.StepCategory.PRE.code() == plan.stepCategory()) {
            try {
                Files.createDirectories(root);
            } catch (Exception e) {
                taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                fail(task, TaskEnums.TaskStage.INIT.name(), stepIndex,
                        "初始化目录创建失败: " + Masking.mask(e.getMessage()));
                return StepOutcome.FAILED;
            }
        }
        JSONObject cfg = parse(step.getConfigJson());
        String command = cfg.getStr("command", "");
        String shell = cfg.getStr("shell", props.getStep().getShell());
        Map<String, String> personalEnv = personalEnvService.loadForUser(
                task.getCreatedByName(), task.getEnvironmentId());
        Map<String, String> env = envAssembler.assemble(project, environment,
                personalEnv, task.getAutoBranch(), task.getSourceBranches(),
                task.getId(), root, task.getAutoCommitSha(), "1");
        env.put("OB_INIT_DIR", initDir(task).toString());
        env.put("OB_BASE_REVISION", task.getBaseRevision() == null ? ""
                : String.valueOf(task.getBaseRevision()));
        env.put("OB_TARGET_REVISION", task.getTargetRevision() == null ? ""
                : String.valueOf(task.getTargetRevision()));
        injectTriggerVars(env, task);
        injectStepResults(env, priorSteps);
        env.putAll(parseEnv(step.getEnvJson()));
        try {
            command = expressionEvaluator.renderCommand(command, env,
                    new StepExpressionRoot(priorSteps, taskContext(task), env));
        } catch (Exception e) {
            taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            logWriter.log(task.getId(), stepIndex, step.getName(), "ERROR",
                    "脚本渲染失败: " + Masking.mask(e.getMessage()));
            fail(task, failedStageOf(plan), stepIndex,
                    "步骤 " + step.getName() + " 渲染失败: " + Masking.mask(e.getMessage()));
            return StepOutcome.FAILED;
        }
        Path workDir = PathGuard.resolveWithin(root, step.getWorkdir() == null ? "." : step.getWorkdir());
        long stepDeadline = System.currentTimeMillis()
                + (step.getTimeoutSeconds() == null ? props.getStep().getDefaultTimeoutSeconds()
                : step.getTimeoutSeconds()) * 1000L;
        long effectiveDeadline = Math.min(stepDeadline, deadlineMillis);
        String commandLine = command == null ? "" : command.replace("\r\n", " ; ").replace("\n", " ; ");
        logWriter.log(task.getId(), stepIndex, step.getName(), "INFO", "$ " + commandLine);

        // SCRIPT 结果契约：一次执行，非 0 立即失败，无轮询不重试
        if (GitCommandRunner.shouldAbort(cancelCheck, deadlineMillis)) {
            taskStep.setStatus(runtime.isCancelled(task.getId())
                    ? TaskEnums.StepStatus.CANCELLED.name() : TaskEnums.StepStatus.TIMEOUT.name());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            return runtime.isCancelled(task.getId()) ? StepOutcome.CANCELLED : StepOutcome.TIMEOUT;
        }
        taskStep.setAttempts(1);
        taskStep.setStatus(TaskEnums.StepStatus.RUNNING.name());
        taskStepRepository.save(taskStep);
        ScriptExecutor.AttemptResult result = scriptExecutor.runOnce(workDir, task.getId(), taskStep,
                step.getName(), command, shell, effectiveDeadline, env);
        taskStep.setExitCode(result.exitCode());
        taskStep.setLastBodyExcerpt(truncate(result.excerpt()));
        taskStep.setLogSize(logWriter.size(task.getId(), stepIndex));
        if (result.cancelled()) {
            taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            logWriter.log(task.getId(), stepIndex, step.getName(), "WARN", "步骤已取消");
            return StepOutcome.CANCELLED;
        }
        if (result.timedOut()) {
            taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
            taskStep.setResultCode(-1);
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            logWriter.log(task.getId(), stepIndex, step.getName(), "ERROR", "步骤超时");
            return StepOutcome.TIMEOUT;
        }
        if (result.exitCode() == 0) {
            taskStep.setStatus(TaskEnums.StepStatus.SUCCESS.name());
            taskStep.setResultCode(0);
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            logWriter.log(task.getId(), stepIndex, step.getName(), "INFO", "步骤成功，退出码=0");
            return StepOutcome.SUCCESS;
        }
        taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
        taskStep.setResultCode(result.exitCode());
        taskStep.setFinishedAt(LocalDateTime.now());
        taskStepRepository.save(taskStep);
        logWriter.log(task.getId(), stepIndex, step.getName(), "ERROR",
                "步骤失败，退出码=" + result.exitCode());
        return StepOutcome.FAILED;
    }

    private StepOutcome runVerificationStep(MergeTask task, StepCatalogService.PlannedStep plan,
                                            TaskStep taskStep, int stepIndex, long deadlineMillis) {
        TriggerStep step = plan.step();
        taskStep.setAttempts(0);
        try {
            VerificationConfig config = verificationService.loadForExecution(step.getConfigJson());
            if (config == null) {
                String message = "部署后验证配置缺失";
                taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                task.setLastVerifyStatus("FAILED");
                task.setLastVerifyMessage(message);
                return StepOutcome.FAILED;
            }
            logWriter.log(task.getId(), stepIndex, step.getName(), "INFO",
                    "开始部署后验证: " + Masking.mask(config.url()) + " (GET) · 延迟 "
                            + config.delaySeconds() + "s · 总超时 " + config.timeoutSeconds()
                            + "s · 间隔 " + config.intervalSeconds() + "s");

            long now = System.currentTimeMillis();
            long delayEnd = now + config.delaySeconds() * 1000L;
            if (delayEnd > now) {
                sleepUntil(task.getId(), Math.min(delayEnd, deadlineMillis), deadlineMillis);
                if (runtime.isCancelled(task.getId())) {
                    taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return StepOutcome.CANCELLED;
                }
                if (System.currentTimeMillis() >= deadlineMillis) {
                    String message = "整体超时";
                    taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    task.setLastVerifyStatus("TIMEOUT");
                    task.setLastVerifyMessage(message);
                    return StepOutcome.TIMEOUT;
                }
            }

            long probeEnd = Math.min(System.currentTimeMillis() + config.timeoutSeconds() * 1000L,
                    deadlineMillis);
            int attempts = 0;
            ProbeAttempt lastResponse = null;
            boolean lastTimedOut = false;
            while (true) {
                now = System.currentTimeMillis();
                if (runtime.isCancelled(task.getId())) {
                    taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return StepOutcome.CANCELLED;
                }
                if (now >= deadlineMillis) {
                    String message = "整体超时";
                    taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    task.setLastVerifyStatus("TIMEOUT");
                    task.setLastVerifyMessage(message);
                    task.setVerifyAttempts(attempts);
                    return StepOutcome.TIMEOUT;
                }
                if (now >= probeEnd) {
                    break;
                }
                long remaining = Math.min(probeEnd - now, deadlineMillis - now);
                long requestBudget = Math.min(config.requestTimeoutSeconds() * 1000L, remaining);
                if (requestBudget <= 0) {
                    break;
                }
                attempts++;
                task.setVerifyAttempts(attempts);
                taskStep.setAttempts(attempts);
                taskStepRepository.save(taskStep);
                ProbeAttempt attempt = probeClient.get(config, requestBudget);
                if (attempt.cancelled() || runtime.isCancelled(task.getId())) {
                    taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return StepOutcome.CANCELLED;
                }
                if (attempt.hasResponse()) {
                    lastResponse = attempt;
                    taskStep.setLastStatusCode(attempt.statusCode());
                    taskStep.setLastBodyExcerpt(verificationService.summarize(attempt));
                } else if (attempt.timedOut()) {
                    lastTimedOut = true;
                }
                boolean matched = verificationService.matches(config, attempt);
                logWriter.log(task.getId(), stepIndex, step.getName(), matched ? "INFO" : "WARN",
                        "验证尝试 #" + attempts + ": " + verificationService.summarize(attempt)
                                + " · " + attempt.elapsedMs() + " ms"
                                + (matched ? " · 验证通过" : ""));
                if (matched) {
                    String message = "验证通过: HTTP " + attempt.statusCode()
                            + "（" + attempts + " 次尝试）";
                    task.setLastVerifyStatus("SUCCESS");
                    task.setLastVerifyMessage(message);
                    taskStep.setStatus(TaskEnums.StepStatus.SUCCESS.name());
                    taskStep.setResultCode(0);
                    taskStep.setLogSize(logWriter.size(task.getId(), stepIndex));
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return StepOutcome.SUCCESS;
                }
                long intervalMillis = config.intervalSeconds() <= 0
                        ? Math.max(100L, props.getStep().getMinPollIntervalMillis())
                        : config.intervalSeconds() * 1000L;
                long waitEnd = Math.min(System.currentTimeMillis() + intervalMillis, probeEnd);
                sleepUntil(task.getId(), waitEnd, deadlineMillis);
                if (runtime.isCancelled(task.getId())) {
                    taskStep.setStatus(TaskEnums.StepStatus.CANCELLED.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    return StepOutcome.CANCELLED;
                }
                if (System.currentTimeMillis() >= deadlineMillis) {
                    String message = "整体超时";
                    taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                    taskStep.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(taskStep);
                    task.setLastVerifyStatus("TIMEOUT");
                    task.setLastVerifyMessage(message);
                    task.setVerifyAttempts(attempts);
                    return StepOutcome.TIMEOUT;
                }
                if (System.currentTimeMillis() >= probeEnd) {
                    break;
                }
            }

            boolean overallTimeout = System.currentTimeMillis() >= deadlineMillis;
            if (overallTimeout) {
                String message = "整体超时";
                task.setLastVerifyStatus("TIMEOUT");
                task.setLastVerifyMessage(message);
                taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.TIMEOUT;
            }
            if (lastResponse != null) {
                StringBuilder expected = new StringBuilder("HTTP " + config.expectedStatus());
                if (config.expectedContent() != null && !config.expectedContent().isEmpty()) {
                    expected.append(" 且包含指定内容");
                }
                String message = "部署后验证失败：返回非期望数据 ("
                        + verificationService.summarize(lastResponse) + "，期望 " + expected + ")";
                task.setLastVerifyStatus("FAILED");
                task.setLastVerifyMessage(Masking.mask(message));
                taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
                taskStep.setLastBodyExcerpt(verificationService.summarize(lastResponse));
                taskStep.setFinishedAt(LocalDateTime.now());
                taskStepRepository.save(taskStep);
                return StepOutcome.FAILED;
            }
            String message = overallTimeout ? "整体超时"
                    : "部署后验证超时: " + (lastTimedOut ? "请求超时/无有效响应" : "无有效响应");
            task.setLastVerifyStatus("TIMEOUT");
            task.setLastVerifyMessage(message);
            taskStep.setStatus(TaskEnums.StepStatus.TIMEOUT.name());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            return StepOutcome.TIMEOUT;
        } catch (Exception e) {
            log.warn("验证步骤执行异常 task={} step={}", task.getId(), stepIndex, e);
            String message = "部署后验证执行异常: " + Masking.mask(String.valueOf(e.getMessage()));
            task.setLastVerifyStatus("FAILED");
            task.setLastVerifyMessage(message);
            taskStep.setStatus(TaskEnums.StepStatus.FAILED.name());
            taskStep.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(taskStep);
            return StepOutcome.FAILED;
        }
    }

    /** 分段等待，响应取消/整体超时；到达 targetMillis 返回 true，否则 false（调用方检查原因）。 */
    private boolean sleepUntil(Long taskId, long targetMillis, long deadlineMillis) {
        while (true) {
            if (runtime.isCancelled(taskId)) {
                return false;
            }
            long now = System.currentTimeMillis();
            if (now >= deadlineMillis) {
                return false;
            }
            if (now >= targetMillis) {
                return true;
            }
            long sleep = Math.min(100L, Math.min(targetMillis - now, deadlineMillis - now));
            try {
                Thread.sleep(Math.max(1L, sleep));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private void terminalFromVerify(MergeTask task, StepOutcome outcome, TaskStep taskStep, int stepIndex) {
        if (outcome == StepOutcome.CANCELLED) {
            finishCancelled(task);
            return;
        }
        release(task);
        String message = task.getLastVerifyMessage();
        if (outcome == StepOutcome.TIMEOUT) {
            task.setStatus(TaskEnums.TaskStatus.TIMEOUT.name());
            task.setFailedStage(TaskEnums.TaskStage.VERIFY.name());
            task.setFailedStepIndex(stepIndex);
            task.setErrorMsg(message == null ? "部署后验证超时" : message);
            task.setMessage("部署后验证超时");
            task.setLastVerifyStatus("TIMEOUT");
            task.setFinishedAt(LocalDateTime.now());
            save(task);
            logWriter.log(task.getId(), stepIndex, taskStep.getName(), "ERROR",
                    task.getErrorMsg());
            return;
        }
        task.setStatus(TaskEnums.TaskStatus.FAILED.name());
        task.setFailedStage(TaskEnums.TaskStage.VERIFY.name());
        task.setFailedStepIndex(stepIndex);
        task.setErrorMsg(message == null ? "部署后验证失败" : message);
        task.setMessage("部署后验证失败");
        task.setLastVerifyStatus("FAILED");
        task.setFinishedAt(LocalDateTime.now());
        save(task);
        logWriter.log(task.getId(), stepIndex, taskStep.getName(), "ERROR",
                task.getErrorMsg());
    }

    private boolean isVerifyPlan(StepCatalogService.PlannedStep plan) {
        return plan != null && plan.builtinKey() == null
                && verificationService.isVerify(plan.step().getConfigJson());
    }

    private void terminalFromAuto(MergeTask task, StepOutcome outcome,
                                  AutoStepExecutor.AutoStepOutcome auto, int stepIndex) {
        if (outcome == StepOutcome.CANCELLED) {
            finishCancelled(task);
            return;
        }
        release(task);
        switch (outcome) {
            case CANCELLED -> finishCancelled(task);
            case TIMEOUT -> {
                task.setStatus(TaskEnums.TaskStatus.TIMEOUT.name());
                task.setFailedStage(auto.failedStage() == null ? TaskEnums.TaskStage.PREPARE.name()
                        : auto.failedStage());
                task.setFailedStepIndex(stepIndex);
                task.setErrorMsg("整体超时");
                task.setFinishedAt(LocalDateTime.now());
                save(task);
            }
            case CONFLICT -> {
                task.setStatus(TaskEnums.TaskStatus.CONFLICT.name());
                task.setFailedStage(TaskEnums.TaskStage.MERGE.name());
                task.setFailedStepIndex(stepIndex);
                task.setErrorMsg(auto.message());
                task.setMessage("合并冲突");
                task.setFinishedAt(LocalDateTime.now());
                save(task);
            }
            case FAILED -> {
                task.setStatus(TaskEnums.TaskStatus.FAILED.name());
                task.setFailedStage(auto.failedStage() == null ? TaskEnums.TaskStage.PREPARE.name()
                        : auto.failedStage());
                task.setFailedStepIndex(stepIndex);
                task.setErrorMsg(auto.message());
                task.setFinishedAt(LocalDateTime.now());
                save(task);
            }
            default -> {
            }
        }
    }

    private void terminalFromScript(MergeTask task, StepOutcome outcome,
                                    StepCatalogService.PlannedStep plan, TaskStep taskStep, int stepIndex) {
        if (outcome == StepOutcome.CANCELLED) {
            finishCancelled(task);
            return;
        }
        release(task);
        String stage = failedStageOf(plan);
        switch (outcome) {
            case CANCELLED -> finishCancelled(task);
            case TIMEOUT -> {
                boolean overall = System.currentTimeMillis() >= overallDeadline(task);
                task.setStatus(overall ? TaskEnums.TaskStatus.TIMEOUT.name()
                        : TaskEnums.TaskStatus.FAILED.name());
                task.setFailedStage(stage);
                task.setFailedStepIndex(stepIndex);
                task.setErrorMsg(overall ? "整体超时" : "步骤超时: " + taskStep.getName());
                task.setFinishedAt(LocalDateTime.now());
                save(task);
            }
            case FAILED -> {
                task.setStatus(TaskEnums.TaskStatus.FAILED.name());
                task.setFailedStage(stage);
                task.setFailedStepIndex(stepIndex);
                task.setErrorMsg("步骤失败: " + taskStep.getName()
                        + " 退出码=" + taskStep.getExitCode());
                task.setFinishedAt(LocalDateTime.now());
                save(task);
            }
            default -> {
            }
        }
    }

    /** MERGE 纯合并任务的项目级内置计划（不准备、不执行用户步骤）。 */
    private List<StepCatalogService.PlannedStep> mergePlans(Project project, boolean hasSources) {
        List<StepCatalogService.PlannedStep> plans = new ArrayList<>();
        List<String> keys = new ArrayList<>(List.of(BuiltinStepKeys.AUTO_CHECK_OR_PULL,
                BuiltinStepKeys.AUTO_MERGE_LOCAL));
        if (gitServiceRemote(project) && !Boolean.FALSE.equals(project.getAutoPush()) && hasSources) {
            keys.add(BuiltinStepKeys.AUTO_PUSH_REMOTE);
        }
        for (String key : keys) {
            BuiltinStepKeys.Builtin info = BuiltinStepKeys.byKey(key);
            TriggerStep synthetic = new TriggerStep();
            synthetic.setName(info.name());
            synthetic.setStepType(TaskEnums.StepType.AUTO.name());
            synthetic.setBuiltinKey(key);
            synthetic.setStepCategory(TaskEnums.StepCategory.AUTO.code());
            plans.add(new StepCatalogService.PlannedStep(plans.size(), synthetic,
                    TaskEnums.StepCategory.AUTO.code(), key, plans.size(), true));
        }
        return plans;
    }

    private boolean gitServiceRemote(Project project) {
        com.onebuild.project.RepoType type = com.onebuild.project.RepoType.of(project.getRepoType());
        return type == com.onebuild.project.RepoType.GIT_HTTP
                || type == com.onebuild.project.RepoType.GIT_SSH;
    }

    private boolean isSvn(Project project) {
        return com.onebuild.project.RepoType.of(project.getRepoType())
                == com.onebuild.project.RepoType.SVN;
    }

    private Path gitServiceWorkspace(Project project) {
        return gitService.workspacePath(project);
    }

    private void writePlanLevelLogs(MergeTask task, Project project,
                                    List<StepCatalogService.PlannedStep> plans, boolean emptySources) {
        if (emptySources) {
            logWriter.log(task.getId(), null, "MERGE", "INFO",
                    (isSvn(project) ? "无来源路径，使用基准路径 " : "无来源分支，使用基分支 ")
                            + project.getBaseBranch());
        }
        boolean hasAuto3 = plans.stream().anyMatch(p -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(p.builtinKey()));
        if (!hasAuto3) {
            String reason;
            if (isSvn(project)) {
                reason = "SVN 无独立远端推送步骤，已随合并提交";
            } else if (gitServiceRemote(project)) {
                reason = "自动推送关闭：目标分支仅保存于本地 bare 缓存，未推送远端";
            } else {
                reason = "FILE_PATH 不适用远程自动推送";
            }
            logWriter.log(task.getId(), null, "PUSH", "INFO", reason);
        }
    }

    private String failedStageOf(StepCatalogService.PlannedStep plan) {
        if (isVerifyPlan(plan)) {
            return TaskEnums.TaskStage.VERIFY.name();
        }
        if (plan.builtinKey() != null) {
            return switch (plan.builtinKey()) {
                case BuiltinStepKeys.AUTO_CHECK_OR_PULL -> TaskEnums.TaskStage.PREPARE.name();
                case BuiltinStepKeys.AUTO_MERGE_LOCAL -> TaskEnums.TaskStage.MERGE.name();
                case BuiltinStepKeys.AUTO_PUSH_REMOTE -> TaskEnums.TaskStage.PUSH.name();
                default -> TaskEnums.TaskStage.EXECUTE.name();
            };
        }
        return plan.stepCategory() == TaskEnums.StepCategory.PRE.code()
                ? TaskEnums.TaskStage.INIT.name() : TaskEnums.TaskStage.EXECUTE.name();
    }

    private TaskEnums.TaskStage stageOf(StepCatalogService.PlannedStep plan) {
        if (isVerifyPlan(plan)) {
            return TaskEnums.TaskStage.VERIFY;
        }
        if (plan.builtinKey() != null) {
            return switch (plan.builtinKey()) {
                case BuiltinStepKeys.AUTO_CHECK_OR_PULL -> TaskEnums.TaskStage.PREPARE;
                case BuiltinStepKeys.AUTO_MERGE_LOCAL -> TaskEnums.TaskStage.MERGE;
                case BuiltinStepKeys.AUTO_PUSH_REMOTE -> TaskEnums.TaskStage.PUSH;
                default -> TaskEnums.TaskStage.EXECUTE;
            };
        }
        return plan.stepCategory() == TaskEnums.StepCategory.PRE.code()
                ? TaskEnums.TaskStage.INIT : TaskEnums.TaskStage.EXECUTE;
    }

    private void setStage(MergeTask task, StepCatalogService.PlannedStep plan) {
        if (isVerifyPlan(plan)) {
            task.setStatus(TaskEnums.TaskStatus.VERIFYING.name());
            task.setStage(TaskEnums.TaskStage.VERIFY.name());
            return;
        }
        if (plan.builtinKey() != null) {
            switch (plan.builtinKey()) {
                case BuiltinStepKeys.AUTO_CHECK_OR_PULL -> {
                    task.setStatus(TaskEnums.TaskStatus.PREPARING.name());
                    task.setStage(TaskEnums.TaskStage.PREPARE.name());
                }
                case BuiltinStepKeys.AUTO_MERGE_LOCAL -> {
                    task.setStatus(TaskEnums.TaskStatus.MERGING.name());
                    task.setStage(TaskEnums.TaskStage.MERGE.name());
                }
                case BuiltinStepKeys.AUTO_PUSH_REMOTE -> {
                    task.setStatus(TaskEnums.TaskStatus.PUSHING.name());
                    task.setStage(TaskEnums.TaskStage.PUSH.name());
                }
                default -> {
                    task.setStatus(TaskEnums.TaskStatus.EXECUTING.name());
                    task.setStage(TaskEnums.TaskStage.EXECUTE.name());
                }
            }
            return;
        }
        if (plan.stepCategory() == TaskEnums.StepCategory.PRE.code()) {
            task.setStatus(TaskEnums.TaskStatus.INITIALIZING.name());
            task.setStage(TaskEnums.TaskStage.INIT.name());
        } else {
            task.setStatus(TaskEnums.TaskStatus.EXECUTING.name());
            task.setStage(TaskEnums.TaskStage.EXECUTE.name());
        }
    }

    private StepOutcome mapAuto(String status) {
        return switch (status) {
            case "SUCCESS" -> StepOutcome.SUCCESS;
            case "FAILED" -> StepOutcome.FAILED;
            case "TIMEOUT" -> StepOutcome.TIMEOUT;
            case "CANCELLED" -> StepOutcome.CANCELLED;
            case "CONFLICT" -> StepOutcome.CONFLICT;
            default -> StepOutcome.FAILED;
        };
    }

    private boolean isEmptySources(MergeTask task) {
        return task.getSourceBranches() == null || task.getSourceBranches().isBlank();
    }

    private Path initDir(MergeTask task) {
        return homeDir().resolve(props.getInit().getDir())
                .resolve(String.valueOf(task.getProjectId()))
                .resolve(String.valueOf(task.getEnvironmentId()));
    }

    private Path homeDir() {
        String home = props.getHome();
        Path base = home == null || home.isBlank() ? Paths.get("") : Paths.get(home);
        return base.toAbsolutePath().normalize();
    }

    private Map<String, String> parseEnv(String json) {
        Map<String, String> env = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return env;
        }
        try {
            JSONObject obj = JSONUtil.parseObj(json);
            for (String key : obj.keySet()) {
                env.put(key, obj.getStr(key));
            }
        } catch (Exception ignored) {
        }
        return env;
    }

    private JSONObject parse(String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private long overallDeadline(MergeTask task) {
        ZoneId zone = ZoneId.of(props.getScheduler().getTimezone());
        int seconds = task.getOverallTimeoutSeconds() == null
                ? props.getTrigger().getDefaultOverallTimeoutSeconds() : task.getOverallTimeoutSeconds();
        LocalDateTime start = task.getStartedAt() == null ? LocalDateTime.now() : task.getStartedAt();
        return start.atZone(zone).toInstant().toEpochMilli() + seconds * 1000L;
    }

    private void markStep(List<TaskStep> steps, Integer stepIndex, String status) {
        steps.stream().filter(s -> s.getStepIndex().equals(stepIndex)).findFirst().ifPresent(s -> {
            s.setStatus(status);
            s.setFinishedAt(LocalDateTime.now());
            taskStepRepository.save(s);
        });
    }

    private void markRemaining(List<TaskStep> steps, Integer currentIndex, String status) {
        steps.stream().filter(s -> s.getStepIndex() > currentIndex
                        && TaskEnums.StepStatus.PENDING.name().equals(s.getStatus()))
                .forEach(s -> {
                    s.setStatus(status);
                    s.setFinishedAt(LocalDateTime.now());
                    taskStepRepository.save(s);
                });
    }

    private boolean willTimeoutBeforeCancel(MergeTask task, long deadline) {
        boolean cancelled = runtime.isCancelled(task.getId());
        boolean timedOut = System.currentTimeMillis() >= deadline;
        return timedOut && (!cancelled || !runtime.isCancelledBefore(task.getId(), deadline));
    }

    private boolean abortIfNeeded(MergeTask task, long deadline, TaskEnums.TaskStage stage) {
        boolean cancelled = runtime.isCancelled(task.getId());
        boolean timedOut = System.currentTimeMillis() >= deadline;
        if (timedOut && (!cancelled || !runtime.isCancelledBefore(task.getId(), deadline))) {
            finishTimeout(task, stage);
            return true;
        }
        if (cancelled) {
            finishCancelled(task);
            return true;
        }
        return false;
    }

    private void finishTimeout(MergeTask task, TaskEnums.TaskStage stage) {
        release(task);
        task.setStatus(TaskEnums.TaskStatus.TIMEOUT.name());
        task.setFailedStage(stage.name());
        task.setErrorMsg("整体超时");
        task.setMessage("整体超时");
        task.setFinishedAt(LocalDateTime.now());
        save(task);
        logWriter.log(task.getId(), null, stage.name(), "WARN", "整体超时");
    }

    private void finishCancelled(MergeTask task) {
        release(task);
        task.setStatus(TaskEnums.TaskStatus.CANCELLED.name());
        task.setFinishedAt(LocalDateTime.now());
        task.setMessage("已取消");
        boolean saved = saveInternal(task);
        logWriter.log(task.getId(), null, "CANCEL", "WARN",
                saved ? "任务已取消" : "任务已被强制取消");
    }

    private void fail(MergeTask task, String failedStage, Integer failedStepIndex, String message) {
        release(task);
        task.setStatus(TaskEnums.TaskStatus.FAILED.name());
        task.setFailedStage(failedStage);
        task.setFailedStepIndex(failedStepIndex);
        task.setErrorMsg(message);
        task.setFinishedAt(LocalDateTime.now());
        save(task);
    }

    private Project loadProject(MergeTask task) {
        return projectRepository.findById(task.getProjectId())
                .orElseThrow(() -> new IllegalStateException("项目不存在"));
    }

    private void save(MergeTask task) {
        saveInternal(task);
    }

    private boolean saveInternal(MergeTask task) {
        if (task.getId() != null) {
            boolean saved = stateGuard.saveUnlessForced(task);
            if (!saved) {
                runtime.markCancel(task.getId());
            }
            return saved;
        }
        taskRepository.save(task);
        return true;
    }

    private void release(MergeTask task) {
        try {
            if (task != null && task.getProjectId() != null && task.getId() != null) {
                lockService.release(task.getProjectId(), task.getId());
            }
        } catch (Exception e) {
            log.warn("释放项目锁失败: task={}", task == null ? null : task.getId(), e);
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        int max = Math.max(2000, props.getStep().getExcerptMaxChars());
        return text.length() > max ? text.substring(text.length() - max) : text;
    }

    void injectTriggerVars(Map<String, String> env, MergeTask task) {
        env.put("OB_TRIGGER_SOURCE", nullToEmpty(task.getTriggerSource()));
        env.put("OB_TRIGGER_EVENT", nullToEmpty(task.getTriggerEventType()));
        env.put("OB_TRIGGER_RULE_ID",
                task.getTriggerRuleId() == null ? "" : String.valueOf(task.getTriggerRuleId()));
        env.put("OB_TRIGGER_RULE_NAME", nullToEmpty(task.getTriggerRuleName()));
        env.put("OB_TRIGGER_BRANCH", nullToEmpty(task.getTriggerBranch()));
        env.put("OB_TRIGGER_TAG", nullToEmpty(task.getTriggerTag()));
        env.put("OB_TRIGGER_COMMIT_SHA", nullToEmpty(task.getTriggerCommitSha()));
        env.put("OB_TRIGGER_ACTOR", nullToEmpty(task.getTriggerActor()));
        env.put("OB_TRIGGER_MR_ID", nullToEmpty(task.getTriggerMrId()));
        env.put("OB_TRIGGER_DELIVERY_ID", nullToEmpty(task.getTriggerDeliveryId()));
        env.put("OB_TRIGGER_PARAMS", nullToEmpty(task.getTriggerParams()));
        env.put("OB_TRIGGER_REVISION",
                task.getTriggerRevision() == null ? "" : String.valueOf(task.getTriggerRevision()));
        env.put("OB_TRIGGER_CHANGED_PATHS", nullToEmpty(task.getTriggerChangedPaths()));
    }

    private void injectStepResults(Map<String, String> env, List<StepResultView> priorSteps) {
        env.put("OB_STEP_COUNT", String.valueOf(priorSteps.size()));
        int budget = Math.max(0, props.getStep().getEnvOutputTotalMaxChars());
        int perVar = Math.max(0, props.getStep().getEnvOutputMaxChars());
        for (StepResultView step : priorSteps) {
            String prefix = "OB_STEP_" + step.getIndex();
            env.put(prefix + "_NAME", nullToEmpty(step.getName()));
            env.put(prefix + "_STATUS", nullToEmpty(step.getStatus()));
            env.put(prefix + "_EXIT_CODE",
                    step.getExitCode() == null ? "" : String.valueOf(step.getExitCode()));
            String output = nullToEmpty(step.getOutput());
            int max = Math.min(perVar, budget);
            if (output.length() > max) {
                output = output.substring(output.length() - max);
            }
            budget -= output.length();
            env.put(prefix + "_OUTPUT", output);
        }
    }

    private TaskExpressionView taskContext(MergeTask task) {
        return new TaskExpressionView(task.getId(), task.getProjectId(), task.getEnvironmentId(),
                task.getBaseBranch(), task.getSourceBranches(), task.getAutoBranch(),
                task.getAutoCommitSha());
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private enum StepOutcome {
        SUCCESS, FAILED, TIMEOUT, CANCELLED, CONFLICT
    }
}
